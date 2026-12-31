# Eval sets (measurement only)

Old/new sets plus four genre sets and an error-case regression set;
numbers are **not comparable across sets** (different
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
- `genre_chat.txt` (81), `genre_ptt.txt` (79), `genre_news.txt` (78),
  `genre_legislative.txt` (78): hand-written for this repo (2027-01-01) in
  chat / forum / government-news / legislative-proceedings style. These are
  style simulations, NOT copied corpus text: PTT posts are author-copyrighted
  and news text licensing varies, so no third-party text is bundled and no
  CC BY-SA material is used. Real-source upgrade paths with clear licenses:
  Executive Yuan news under OGDL-Taiwan-1.0
  (https://www.ey.gov.tw/opendata/BF42D887A7B414E2/154, attribution required)
  and the Legislative Yuan open data platform
  (https://data.ly.gov.tw/developer.action). Until then, treat genre numbers
  as regression signals, not corpus-representative accuracy.
  Split: even non-comment line index = dev (tune here), odd = test (report).
- `error_cases.txt` (22): user-reported / known decoder errors. Cases enter
  ONLY from sentences the user manually pastes to the assistant or explicitly
  exports; the IME never auto-records input for this set and the visible
  input-history feature is never mined. Add with
  `python3 eval/add_case.py "我想打的句子" --got "實際跑出來的"`.
  Cases stay forever once added, fixed or not.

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
# One command: old/new + four genres (with dev/test) + error cases,
# daqian11 and daqian41. --check fails if any top1 drops >0.5pp vs baseline.
python3 eval/run_all.py --baseline eval/baseline.json --check
python3 eval/run_all.py --write-baseline eval/baseline.json  # after a verified improvement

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

### 2027-01-01 four-genre bench + error-case loop baseline (desktop)

Same lexicon/decoder as the bigram batch above (de6d7cf); this batch adds
measurement only, no decoder change. Full numbers in `eval/baseline.json`
(regenerate with `python3 eval/run_all.py --write-baseline eval/baseline.json`).

| set | daqian11 top1 (top5) | daqian41 top1 (top5) |
|---|---|---|
| chat (81) | 25/81 = 30.9% (44.4%) | 55/81 = 67.9% (85.2%) |
| ptt-style (79) | 32/79 = 40.5% (46.8%) | 47/79 = 59.5% (82.3%) |
| news-style (78) | 41/78 = 52.6% (52.6%) | 53/78 = 67.9% (80.8%) |
| legislative-style (78) | 26/78 = 33.3% (39.7%) | 39/78 = 50.0% (74.4%) |
| error_cases (22) | 14/22 = 63.6% (77.3%) | 17/22 = 77.3% (81.8%) |

Dev/test halves are recorded per genre in baseline.json; tune on dev,
report test. Genre sets are small hand-written style sets, so a single
sentence is ~1.3pp: use them as regression gates (run_all --check, >0.5pp
drop fails), not as precise accuracy claims. Error cases still failing
include 我想去市場 / 我下午搭捷運 / 我去買水果 (see error_cases.txt).
