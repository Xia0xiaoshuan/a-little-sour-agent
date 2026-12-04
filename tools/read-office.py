# -*- coding: utf-8 -*-
"""把 docx / pptx 的正文抽成纯文本，用于阅读作业要求与模板。

用法：python read-office.py <文件> [最多字符数]
"""
from __future__ import annotations

import sys
import zipfile
from pathlib import Path

from docx import Document


def docx_text(path: Path) -> str:
    doc = Document(path)
    out = []
    for p in doc.paragraphs:
        t = p.text.strip()
        if t:
            out.append(t)
    for table in doc.tables:
        for row in table.rows:
            cells = [c.text.strip().replace("\n", " ") for c in row.cells]
            line = " | ".join(c for c in cells if c)
            if line:
                out.append(line)
    return "\n".join(out)


def pptx_text(path: Path) -> str:
    out = []
    with zipfile.ZipFile(path) as z:
        names = sorted(n for n in z.namelist()
                       if n.startswith("ppt/slides/slide") and n.endswith(".xml"))
        for name in names:
            xml = z.read(name).decode("utf-8", errors="replace")
            import re
            chunks = re.findall(r"<a:t>(.*?)</a:t>", xml, re.S)
            if chunks:
                out.append(f"--- {name} ---")
                out.extend(chunks)
    return "\n".join(out)


def main(path_str: str, limit: int) -> int:
    path = Path(path_str)
    suffix = path.suffix.lower()
    if suffix == ".docx":
        text = docx_text(path)
    elif suffix == ".pptx":
        text = pptx_text(path)
    elif suffix in (".txt", ".py", ".sql", ".md", ".csv"):
        text = path.read_text(encoding="utf-8", errors="replace")
    else:
        print(f"不支持的类型：{suffix}")
        return 2
    print(f"=== {path.name} （{len(text)} 字）===")
    print(text[:limit])
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 6000))
