# -*- coding: utf-8 -*-
"""Crude .doc (OLE2 Word 97) text sniffing without any external dependency.

A Chinese Word 97 document stores its body text as UTF-16LE inside the
WordDocument stream. Decoding the whole file as UTF-16LE and keeping runs that
are dense in CJK / ASCII word characters surfaces the text well enough to read
a syllabus heading list -- it is not a faithful converter, it is a reader.

Usage:
    python doc-sniff.py <file.doc> [min-len]
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ALLOWED = re.compile(r"[\u4e00-\u9fff\u3000-\u303f\uff01-\uff5e0-9A-Za-z\s\.\,\:\;\(\)\-\%\/\u2018\u2019\u201c\u201d]")
RUNS = re.compile(r"[\u4e00-\u9fff\u3000-\u303f\uff01-\uff5e0-9A-Za-z\s\.\,\:\;\(\)\-\%\/\u2018\u2019\u201c\u201d]{6,}")


def sniff(path: Path, min_len: int) -> int:
    raw = path.read_bytes()
    text = raw.decode("utf-16-le", errors="ignore")
    kept = []
    for run in RUNS.findall(text):
        run = re.sub(r"\s+", " ", run).strip()
        if len(run) < min_len:
            continue
        if len(ALLOWED.findall(run)) / max(len(run), 1) < 0.85:
            continue
        kept.append(run)
    # 去重但保序
    seen = set()
    out = []
    for line in kept:
        if line in seen:
            continue
        seen.add(line)
        out.append(line)
    print(f"### {path.name}  ({len(raw)} bytes, {len(out)} runs)", flush=True)
    for line in out:
        print(line, flush=True)
    return 0


if __name__ == "__main__":
    target = Path(sys.argv[1])
    floor = int(sys.argv[2]) if len(sys.argv) > 2 else 6
    raise SystemExit(sniff(target, floor))
