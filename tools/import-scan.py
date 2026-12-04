"""把扫描结果直接导入工作台的学习通模块，省掉手工导出再导入。

用法：python import-scan.py <端口> <扫描jsonl> [--all]
默认只导入未交的作业。
"""
import json
import sys
import urllib.request
from pathlib import Path

port = int(sys.argv[1])
source = Path(sys.argv[2])
include_done = "--all" in sys.argv
BASE = f"http://127.0.0.1:{port}"


def call(path, body=None):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    request = urllib.request.Request(BASE + path, data=data, method="POST" if data else "GET",
                                     headers={"Content-Type": "application/json; charset=utf-8",
                                              "Origin": BASE})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


existing = {item["id"] for item in call("/api/coursework")}
print(f"库中已有 {len(existing)} 条作业")

imported = 0
skipped = 0
for line in source.read_text(encoding="utf-8").splitlines():
    line = line.strip()
    if not line:
        continue
    try:
        row = json.loads(line).get("assignment")
    except json.JSONDecodeError:
        continue
    if not row:
        continue
    if row.get("done") and not include_done:
        skipped += 1
        continue
    assignment = {
        "courseId": row["courseId"],
        "workId": row["workId"],
        "course": row["course"],
        "title": row["title"],
        "due": row.get("due") or "",
        "instructions": (row.get("instructions") or "")[:2200],
        "done": bool(row.get("done")),
    }
    try:
        call("/api/coursework/save", {"assignment": assignment, "version": 0})
        imported += 1
    except Exception as exc:
        # 已存在同一条记录时服务端会按版本冲突拒绝，这里继续处理下一条。
        skipped += 1
        print(f"  跳过 {assignment['course']} / {assignment['title']}：{str(exc)[:60]}")

print(f"导入 {imported} 条，跳过 {skipped} 条")
final = call("/api/coursework")
print(f"导入后库中共 {len(final)} 条")
for item in final[:8]:
    a = item["assignment"]
    print(f"  · {a['course']} / {a['title']}")
