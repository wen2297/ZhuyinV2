# Eval sets (ported from Zhuyin v1, measurement only)

Two eval sets; numbers are **not comparable across sets** (different
difficulty/length), and layout changes input ambiguity. Always state
set + layout with a number. These files are desktop measurement inputs
only — they are not bundled into the APK.

## Provenance / licensing

- `sentences.txt` (481): hand-written short everyday sentences, copied
  unchanged from Zhuyin v1 (`wen2297/Zhuyin`, `eval/sentences.txt`).
- `sentences_v2.txt` (3000): held-out Tatoeba Chinese (`cmn`) sentences,
  CC BY 2.0 FR (https://downloads.tatoeba.org/exports/per_language/cmn/),
  built deterministically (seed 42) by Zhuyin v1
  `scripts/train_neural_model.py build-eval`; Tatoeba sentence ids and the
  filter rules are recorded in the file header. No new corpus was added.

## Protocol

Same as Zhuyin v1 `scripts/eval_decoder.py`: words are space-separated;
input is simulated as the concatenated toneless key codes of each word's
highest-scoring reading in the shipped V2 lexicon (no tone anchors, no
left context, no personal learning). A hit means the top candidate equals
the whole sentence. Words missing from the V2 lexicon fall back to
per-character readings; sentences with a character missing entirely are
reported as `untypable` and counted as misses in the headline rate.

## Running

```sh
cargo run --release --manifest-path rust_core/Cargo.toml --example eval_decoder -- \
  --sentences eval/sentences.txt --layout daqian11
cargo run --release --manifest-path rust_core/Cargo.toml --example eval_decoder -- \
  --sentences eval/sentences_v2.txt --layout daqian11 --show-misses 10
# layouts: daqian11 (V2 default) | nokia10 | orthogonal9 | daqian41
```

## Results

### 2026-12-31 baseline (lexicon 165,390 entries / 150,502 bigrams, desktop)

| set | daqian11 (default) | nokia10 | orthogonal9 | daqian41 |
|---|---|---|---|---|
| sentences.txt (481) | 247/481 = 51.4% (top5 58.6%) | 37/481 = 7.7% | 153/481 = 31.8% | 330/481 = 68.6% (top5 81.3%) |
| sentences_v2.txt (3000) | 465/3000 = 15.5% (top5 21.6%) | 58/3000 = 1.9% | 319/3000 = 10.6% | 1152/3000 = 38.4% (top5 56.4%) |

`untypable`: 0/481 and 17/3000. `fallback_words`: 5 and 191.

### 2027-01-01 real-corpus bigram + decoder sweep (lexicon 165,407 entries / 300,432 bigrams, desktop)

chewing_v4 real-corpus bigrams (CC BY 4.0, see NOTICE.md) merged with
derived+curated pairs (cap 300k, joint-count priority), DP entries per
node 5->8, beam/prev diversity caps. Decoder parameter sweep
(boundary/length-comp/trusted/bigram-scale) on the dev half of
sentences_v2 (even lines) found the shipped defaults near-optimal;
the best dev combo regressed on the held-out half, so defaults stayed.

| set | daqian11 (default) | daqian41 |
|---|---|---|
| sentences.txt (481) | 278/481 = 57.8% (top5 65.5%) | 340/481 = 70.7% (top5 85.4%) |
| sentences_v2.txt (3000) | 642/3000 = 21.4% (top5 27.8%) | 1307/3000 = 43.6% (top5 62.1%) |

Dev/test halves of sentences_v2 (daqian11): 291/1500 = 19.4% /
351/1500 = 23.4%. Baseline was 51.4% / 15.5% (daqian11) and
68.6% / 38.4% (daqian41). Known remaining misses include
我想去市場 (top1 我香取慎吾) and 我下午搭捷運 (top1 我下午大捷運):
the correct paths exist but lose on unigram mass; fixing those needs
the next lever (frequency modernization / personal bigram), not more
bigram weight (scale 1500+ regressed dev sharply).

### Zhuyin v1 reference (HTC/觸寶 11-key, official basis, for comparison)

| set | v1 top-1 |
|---|---|
| sentences.txt (481) | 302/481 = 62.8% |
| sentences_v2.txt (3000) | 967/3000 = 32.2% |

Caveats: v1 numbers come from its HTC 11-key layout + SQLite lexicon +
corpus bigram + neural embedding model; V2 daqian11 has a different key
mapping, a McBopomofo-derived lexicon, collision-filtered bigrams and no
neural model. The comparison shows where V2 stands, not a like-for-like
decoder-only delta. V2 daqian41 (exact symbols) scores above v1's 9-grid
numbers on both sets, as expected with zero key ambiguity.
