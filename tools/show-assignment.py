"""打印指定课程未交作业的完整要求文本。"""
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
wanted = set(sys.argv[2:])
seen = set()
for line in path.read_text(encoding="utf-8").splitlines():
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
    if row["course"] not in wanted:
        continue
    key = (row["course"], row["title"])
    if key in seen:
        continue
    seen.add(key)
    print("=" * 70)
    print(f"[{row['course']}] {row['title']}   workId={row['workId']}")
    text = (row.get("instructions") or "").strip()
    print(text[:1200] if text else "(无题目正文)")
    attach = row.get("attachments") or []
    if attach:
        print("附件：" + "、".join(a.get("text", "").split("\n")[0]
                                 for a in attach if a.get("kind") == "text"))
