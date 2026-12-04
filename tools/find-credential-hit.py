"""定位凭据正则到底命中了作业正文里的哪一段。"""
import json
import re
import sys
from pathlib import Path

KEY = re.compile(r"(?i)(?:api[_-]?key|password|passwd|token|secret)\s*[:=]\s*(\S+)")
BEARER = re.compile(r"(?i)Bearer\s+[A-Za-z0-9._-]{10,}")
SHAPE = re.compile(r"sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}")
STRIP = re.compile(r"^[\"'`]|[\"'`,;)]+$")

text = None
for line in Path(sys.argv[1]).read_text(encoding="utf-8").splitlines():
    line = line.strip()
    if not line:
        continue
    try:
        row = json.loads(line).get("assignment")
    except json.JSONDecodeError:
        continue
    if row and "LSTM" in row.get("title", ""):
        text = (row.get("instructions") or "")[:2200]
        break

if text is None:
    print("没找到作业")
    sys.exit(1)

print(f"正文 {len(text)} 字")
print("KEY_VALUE 命中：")
for match in KEY.finditer(text):
    value = STRIP.sub("", match.group(1))
    print(f"   {match.group(0)[:70]!r} -> 值 {value!r} 长度 {len(value)}")
print("BEARER 命中:", bool(BEARER.search(text)))
print("TOKEN_SHAPE 命中:", bool(SHAPE.search(text)))
