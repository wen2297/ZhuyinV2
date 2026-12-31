#!/usr/bin/env python3
"""One-command eval bench: old/new sets + four genres + error cases.

Runs the Rust eval_decoder example for each set x layout, with dev/test
splits for the genre sets (even line = dev, odd = test; tune on dev only,
report test). Desktop measurement only; nothing here ships in the APK.

Usage:
  python3 eval/run_all.py                 # daqian11 + daqian41, all sets
  python3 eval/run_all.py --layout daqian11
  python3 eval/run_all.py --baseline eval/baseline.json --check
      # compare against recorded baseline; exit 1 if any top1 drops >0.5pp
  python3 eval/run_all.py --write-baseline eval/baseline.json

Prerequisite: lexicon bin must match shipped decoder data. CI rebuilds it
via scripts/build_lexicon.py; locally run that first after decoder changes.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SETS = [
    ("old481", "eval/sentences.txt", False),
    ("new3000", "eval/sentences_v2.txt", False),
    ("chat", "eval/genre_chat.txt", True),
    ("ptt", "eval/genre_ptt.txt", True),
    ("news", "eval/genre_news.txt", True),
    ("legislative", "eval/genre_legislative.txt", True),
    ("error_cases", "eval/error_cases.txt", False),
]
LINE = re.compile(r"top1=(\d+)/(\d+)=([\d.]+)% top5=(\d+)/\d+=([\d.]+)% untypable=(\d+)")


def run_one(path: str, layout: str, split_mod: int = 1, split_rem: int = 0) -> dict:
    cargo = shutil.which("cargo") or os.path.expanduser("~/.cargo/bin/cargo")
    cmd = [
        cargo, "run", "--release", "--quiet",
        "--manifest-path", "rust_core/Cargo.toml",
        "--example", "eval_decoder", "--",
        "--sentences", path, "--layout", layout,
        "--split-mod", str(split_mod), "--split-rem", str(split_rem),
    ]
    out = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True)
    if out.returncode != 0:
        print(out.stdout, out.stderr, file=sys.stderr)
        raise SystemExit(f"eval failed: {path} {layout}")
    m = LINE.search(out.stdout)
    if not m:
        raise SystemExit(f"cannot parse eval output: {out.stdout!r}")
    hits, total, top1, top5_hits, top5, untypable = m.groups()
    return {
        "hits": int(hits), "total": int(total), "top1_pct": float(top1),
        "top5_pct": float(top5), "untypable": int(untypable),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--layout", action="append", default=[],
                    help="repeatable; default daqian11 and daqian41")
    ap.add_argument("--baseline", default="")
    ap.add_argument("--check", action="store_true",
                    help="fail if any top1 drops >0.5pp vs baseline")
    ap.add_argument("--write-baseline", default="")
    args = ap.parse_args()
    layouts = args.layout or ["daqian11", "daqian41"]

    results = {}
    print(f"{'set':<28}{'layout':<10}{'top1':>14}{'top5':>8}{'untyp':>7}")
    for name, path, split in SETS:
        variants = [(name, 1, 0)]
        if split:
            variants += [(f"{name}/dev", 2, 0), (f"{name}/test", 2, 1)]
        for label, mod, rem in variants:
            for layout in layouts:
                r = run_one(path, layout, mod, rem)
                results[f"{label}|{layout}"] = r
                print(f"{label:<28}{layout:<10}"
                      f"{r['hits']}/{r['total']}={r['top1_pct']:.1f}%".rjust(14)
                      + f"{r['top5_pct']:>7.1f}%{r['untypable']:>7}")

    if args.write_baseline:
        with open(os.path.join(ROOT, args.write_baseline), "w", encoding="utf-8") as f:
            json.dump(results, f, ensure_ascii=False, indent=1, sort_keys=True)
        print(f"baseline written: {args.write_baseline}")
    if args.check:
        if not args.baseline:
            print("--check needs --baseline", file=sys.stderr)
            return 2
        with open(os.path.join(ROOT, args.baseline), encoding="utf-8") as f:
            base = json.load(f)
        bad = []
        for key, r in results.items():
            if key in base and r["top1_pct"] < base[key]["top1_pct"] - 0.5:
                bad.append(f"{key}: {base[key]['top1_pct']:.1f}% -> {r['top1_pct']:.1f}%")
        if bad:
            print("REGRESSION vs baseline:\n  " + "\n  ".join(bad))
            return 1
        print("no regression vs baseline (>0.5pp top1 drop)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
