"""汇总扫描结果：列出所有未交作业，便于确认清单完整性。"""
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
rows, warnings, courses = [], [], []
for line in path.read_text(encoding="utf-8").splitlines():
    line = line.strip()
    if not line:
        continue
    try:
        item = json.loads(line)
    except json.JSONDecodeError:
        continue
    if "assignment" in item:
        rows.append(item["assignment"])
    elif "course" in item:
        courses.append(item["course"])
    elif "warning" in item:
        warnings.append(item["warning"])

print(f"课程 {len(courses)} 门：{'、'.join(dict.fromkeys(courses))}")
print(f"作业条目 {len(rows)} 条，其中未交 {sum(1 for r in rows if not r.get('done'))} 条")
print()
open_rows = [r for r in rows if not r.get("done")]
by_course = {}
for row in open_rows:
    by_course.setdefault(row["course"], []).append(row)
for course, items in by_course.items():
    print(f"[{course}] {len(items)} 条未交")
    for item in items:
        attach = item.get("attachments") or []
        names = [a.get("text", "").split("\n")[0] for a in attach if a.get("kind") == "text"]
        flag = ("  附件：" + "、".join(names)) if names else ""
        kind = item.get("instructions", "").split("\n")[0][:12].replace("\n", " ")
        print(f"   - {item['title']}  {kind}{flag}")
if warnings:
    print("\n警告：" + "；".join(warnings[:8]))
