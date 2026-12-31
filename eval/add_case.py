#!/usr/bin/env python3
"""Append a user-reported error case to eval/error_cases.txt.

Privacy: this tool only ever receives a sentence the user manually pasted
to the assistant (or explicitly exported). Nothing is auto-collected from
the IME or from input history.

Usage:
  python3 eval/add_case.py "我想去市場" --got "我香取慎吾"
  python3 eval/add_case.py "我 想 去 市場"        # pre-segmented is fine
Segmentation: if the sentence has no spaces it is stored as-is; the eval
tool falls back to per-character readings. Adding spaces between words
gives the eval a cleaner reading simulation, so segment when known.
"""
import argparse
import datetime
import os
import sys

PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "error_cases.txt")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("sentence", help="the sentence the user meant to type")
    ap.add_argument("--got", default="", help="what the IME actually produced")
    ap.add_argument("--date", default=datetime.date.today().isoformat())
    args = ap.parse_args()

    sentence = " ".join(args.sentence.split())
    if not sentence:
        print("empty sentence", file=sys.stderr)
        return 2
    existing = set()
    if os.path.exists(PATH):
        with open(PATH, encoding="utf-8") as f:
            existing = {l.strip() for l in f if l.strip() and not l.startswith("#")}
    target = sentence.replace(" ", "")
    if any(e.replace(" ", "") == target for e in existing):
        print(f"already in set: {sentence}")
        return 0
    with open(PATH, "a", encoding="utf-8") as f:
        note = f"# reported {args.date}"
        if args.got:
            note += f", top1 was {args.got}"
        f.write(f"{note}\n{sentence}\n")
    print(f"added: {sentence}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
