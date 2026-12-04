# -*- coding: utf-8 -*-
"""从扫描结果里挑出指定课程的作业标题与要求正文，便于逐题核对。"""
import json
import os
import sys
from pathlib import Path

path = Path(os.path.expandvars(r"%TEMP%\lt-scan-all.jsonl"))
course = sys.argv[1] if len(sys.argv) > 1 else "信息内容安全"
show_full = "--full" in sys.argv
keyword = ""
for arg in sys.argv[2:]:
    if not arg.startswith("--"):
        keyword = arg

seen = set()
for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
    line = line.strip()
    if not line:
        continue
    try:
        item = json.loads(line)
    except json.JSONDecodeError:
        continue
    row = item.get("assignment")
    if not row or row.get("course") != course:
        continue
    title = row.get("title", "")
    if title in seen:
        continue
    if keyword and keyword not in title:
        continue
    seen.add(title)
    print("=" * 70)
    print(f"{title}   done={row.get('done')}  workId={row.get('workId')}")
    text = (row.get("instructions") or "").strip()
    if show_full:
        print(text)
    else:
        print(text[:700] + ("…" if len(text) > 700 else ""))
    attach = row.get("attachments") or []
    if attach:
        print("附件：" + "、".join(a.get("text", "").split("\n")[0]
                                 for a in attach if a.get("kind") == "text"))
