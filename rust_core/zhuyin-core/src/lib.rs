pub mod decoder;
pub mod layout;
pub mod lexicon;
pub mod next_word;
pub mod personal_lexicon;
pub mod phonology;
pub mod syllables_data;

#[cfg(test)]
mod tests;

pub use decoder::{
    Candidate, ComposingSegment, DecodeSnapshot, DecoderEngine, DecoderParams, HeadSyllableOption,
    InputToken, SpatialChoice, SpatialKeyChoice, MAX_BEAM_NODES,
};
pub use layout::{compute_collision_metrics, CollisionMetrics, LayoutId, LayoutMap};
pub use lexicon::{LexiconEntry, StaticLexicon};
pub use personal_lexicon::{
    is_ambiguous_ending_word, PersonalBigram, PersonalEntry, PersonalLexicon, REVERT_WINDOW_MS,
};
pub use phonology::PhonologyTable;

/// Zero-dependency UTF-8 JSON serializer for `DecodeSnapshot` (used across thin JNI ByteArray boundary).
pub fn snapshot_to_json(snap: &DecodeSnapshot) -> String {
    let mut out = String::with_capacity(
        384 + snap.candidates.len() * 56
            + snap.segments.len() * 48
            + snap.head_syllables.len() * 40,
    );
    out.push_str("{\"sessionId\":");
    out.push_str(&snap.session_id.to_string());
    out.push_str(",\"layout\":");
    out.push_str(&(snap.layout as u8).to_string());
    out.push_str(",\"reading\":");
    push_json_str(&mut out, &snap.composing_reading);
    out.push_str(",\"dimmingMask\":");
    out.push_str(&snap.dimming_mask.to_string());
    out.push_str(",\"validTonesMask\":");
    out.push_str(&snap.valid_tones_mask.to_string());
    out.push_str(",\"activeTone\":");
    out.push_str(&snap.active_tone.to_string());
    out.push_str(",\"expectingTone\":");
    out.push_str(if snap.expecting_tone { "true" } else { "false" });
    out.push_str(",\"tokenCount\":");
    out.push_str(&snap.token_count.to_string());
    out.push_str(",\"focusStart\":");
    match snap.focus_start {
        Some(v) => out.push_str(&v.to_string()),
        None => out.push_str("-1"),
    }
    out.push_str(",\"focusEnd\":");
    match snap.focus_end {
        Some(v) => out.push_str(&v.to_string()),
        None => out.push_str("-1"),
    }
    out.push_str(",\"headSyllables\":[");
    for (i, hs) in snap.head_syllables.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str("{\"sid\":");
        out.push_str(&hs.syllable_id.to_string());
        out.push_str(",\"text\":");
        push_json_str(&mut out, &hs.text);
        out.push_str(",\"end\":");
        out.push_str(&hs.end_token.to_string());
        out.push_str(",\"selected\":");
        out.push_str(if hs.selected { "true" } else { "false" });
        out.push('}');
    }
    out.push_str("],\"segments\":[");
    for (i, seg) in snap.segments.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str("{\"text\":");
        push_json_str(&mut out, &seg.text);
        out.push_str(",\"reading\":");
        push_json_str(&mut out, &seg.reading);
        out.push_str(",\"start\":");
        out.push_str(&seg.start_token.to_string());
        out.push_str(",\"end\":");
        out.push_str(&seg.end_token.to_string());
        out.push_str(",\"locked\":");
        out.push_str(if seg.locked { "true" } else { "false" });
        out.push('}');
    }
    out.push_str("],\"candidates\":[");
    for (i, c) in snap.candidates.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str("{\"text\":");
        push_json_str(&mut out, &c.text);
        out.push_str(",\"reading\":");
        push_json_str(&mut out, &c.reading);
        // Omit start when 0 (the common case) to keep per-key JSON small.
        if c.start_token > 0 {
            out.push_str(",\"start\":");
            out.push_str(&c.start_token.to_string());
        }
        out.push_str(",\"consumed\":");
        out.push_str(&c.consumed_tokens.to_string());
        out.push_str(",\"full\":");
        out.push_str(if c.is_full_sentence { "true" } else { "false" });
        out.push_str(",\"correction\":");
        out.push_str(if c.is_correction { "true" } else { "false" });
        out.push('}');
    }
    out.push_str("]}");
    out
}

fn push_json_str(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

/// Magic header for compact little-endian binary DecodeSnapshot wire format (Phase 3B).
/// Eliminates `org.json.JSONObject` allocation & GC churn on Android hot keystroke path.
pub const SNAPSHOT_BINARY_MAGIC: &[u8; 4] = b"ZHB1";

#[inline]
fn push_len_utf8(out: &mut Vec<u8>, s: &str) {
    let bytes = s.as_bytes();
    let len = bytes.len().min(u16::MAX as usize);
    out.extend_from_slice(&(len as u16).to_le_bytes());
    out.extend_from_slice(&bytes[..len]);
}

/// Serialize a `DecodeSnapshot` into compact little-endian binary (`ZHB1`),
/// reusing the caller-provided buffer to avoid per-keystroke heap reallocations.
pub fn snapshot_into_binary(snap: &DecodeSnapshot, out: &mut Vec<u8>) {
    out.clear();
    let est = 64
        + snap.composing_reading.len()
        + snap.head_syllables.len() * 16
        + snap.segments.len() * 24
        + snap.candidates.len() * 32;
    if out.capacity() < est {
        out.reserve(est - out.capacity());
    }

    // Fixed 30-byte header
    out.extend_from_slice(SNAPSHOT_BINARY_MAGIC);
    out.extend_from_slice(&snap.session_id.to_le_bytes());
    out.push(snap.layout as u8);
    out.push(snap.valid_tones_mask);
    out.push(snap.active_tone);
    out.push(if snap.expecting_tone { 1u8 } else { 0u8 });
    out.extend_from_slice(&snap.dimming_mask.to_le_bytes());
    out.extend_from_slice(&(snap.token_count.min(u16::MAX as usize) as u16).to_le_bytes());
    let f_start: i16 = snap
        .focus_start
        .map(|v| v.min(i16::MAX as usize) as i16)
        .unwrap_or(-1);
    let f_end: i16 = snap
        .focus_end
        .map(|v| v.min(i16::MAX as usize) as i16)
        .unwrap_or(-1);
    out.extend_from_slice(&f_start.to_le_bytes());
    out.extend_from_slice(&f_end.to_le_bytes());

    // Composing reading
    push_len_utf8(out, &snap.composing_reading);

    // Head syllables
    let hs_count = snap.head_syllables.len().min(u16::MAX as usize);
    out.extend_from_slice(&(hs_count as u16).to_le_bytes());
    for hs in snap.head_syllables.iter().take(hs_count) {
        out.extend_from_slice(&hs.syllable_id.to_le_bytes());
        out.extend_from_slice(&(hs.end_token.min(u16::MAX as usize) as u16).to_le_bytes());
        out.push(if hs.selected { 1u8 } else { 0u8 });
        push_len_utf8(out, &hs.text);
    }

    // Segments
    let seg_count = snap.segments.len().min(u16::MAX as usize);
    out.extend_from_slice(&(seg_count as u16).to_le_bytes());
    for seg in snap.segments.iter().take(seg_count) {
        out.extend_from_slice(&(seg.start_token.min(u16::MAX as usize) as u16).to_le_bytes());
        out.extend_from_slice(&(seg.end_token.min(u16::MAX as usize) as u16).to_le_bytes());
        out.push(if seg.locked { 1u8 } else { 0u8 });
        push_len_utf8(out, &seg.text);
        push_len_utf8(out, &seg.reading);
    }

    // Candidates
    let cand_count = snap.candidates.len().min(u16::MAX as usize);
    out.extend_from_slice(&(cand_count as u16).to_le_bytes());
    for c in snap.candidates.iter().take(cand_count) {
        out.extend_from_slice(&(c.start_token.min(u16::MAX as usize) as u16).to_le_bytes());
        out.extend_from_slice(&(c.consumed_tokens.min(u16::MAX as usize) as u16).to_le_bytes());
        let mut flags = 0u8;
        if c.is_full_sentence {
            flags |= 1;
        }
        if c.is_correction {
            flags |= 2;
        }
        out.push(flags);
        push_len_utf8(out, &c.text);
        push_len_utf8(out, &c.reading);
    }
}

/// Serialize a `DecodeSnapshot` into compact little-endian binary (`ZHB1`).
/// Typically ~350–500 bytes for `top_k = 12` (vs ~7 KB JSON) with zero escaping or HashMap overhead.
pub fn snapshot_to_binary(snap: &DecodeSnapshot) -> Vec<u8> {
    let mut out = Vec::new();
    snapshot_into_binary(snap, &mut out);
    out
}

