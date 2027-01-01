pub mod decoder;
pub mod layout;
pub mod lexicon;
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
