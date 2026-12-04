# -*- coding: utf-8 -*-
"""按扫描结果统计每门课未交作业的条数，并列出具体标题。"""
import json
import os
from collections import defaultdict
from pathlib import Path

path = Path(os.path.expandvars(r"%TEMP%\lt-scan-all.jsonl"))
pending = defaultdict(dict)
for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
    line = line.strip()
    if not line:
        continue
    try:
        item = json.loads(line)
    except json.JSONDecodeError:
        continue
    row = item.get("assignment")
    if not row or row.get("done"):
        continue
    pending[row["course"]][row["title"]] = row.get("workId")

total = 0
for course, works in sorted(pending.items(), key=lambda kv: -len(kv[1])):
    print(f"{course}：{len(works)} 条")
    for title, work_id in works.items():
        clean = title.replace("\u200b", "").strip()
        print(f"    {clean}")
    total += len(works)
print()
print(f"合计未交 {total} 条，涉及 {len(pending)} 门课程")
