"""检查生成的 docx 是否带有 AI 痕迹（星号、圆点、Markdown 标记），并报告结构。"""
import re
import sys
from pathlib import Path

from docx import Document

# 注意：单个 * 在 SQL（SELECT *）和代码里是正常内容，只有成对的 ** 才是 Markdown 强调符号。
BAD = ["•", "▪", "◦", "‣", "###", "##", "**", "```"]
# 只有出现在行首才算 AI 痕迹：中文里的间隔号「·」在外文译名里是正常标点；
# 「1. 2. 3.」在中文分步说明里是正常编号，不能当成 Markdown 列表来判。
LINE_START_MARKS = ["- ", "·", "* "]


def check(path: Path):
    doc = Document(path)
    paras = [p.text for p in doc.paragraphs]
    text = "\n".join(paras)
    hits = []
    for mark in BAD:
        if mark in text:
            hits.append(mark)
    for mark in LINE_START_MARKS:
        if any(p.lstrip().startswith(mark) for p in paras):
            hits.append("行首 " + mark.strip())
    # 成对强调：*重点* 这种写法是明显的 Markdown 残留。
    # 注意 SELECT * FROM 里只有一个星号，不会被这条规则命中。
    if re.search(r"(?<!\*)\*[^\s*][^*\n]{0,60}\*(?!\*)", text):
        hits.append("成对强调 *…*")
    images = sum(1 for r in doc.part.rels.values() if "image" in r.reltype)
    styles = set()
    for p in doc.paragraphs:
        for r in p.runs:
            rpr = r._element.rPr
            east = rpr.rFonts.get("{http://schemas.openxmlformats.org/wordprocessingml/2006/main}eastAsia") if rpr is not None and rpr.rFonts is not None else None
            styles.add((east, r.font.size.pt if r.font.size else None))
    indents = sum(1 for p in doc.paragraphs if p.paragraph_format.first_line_indent)
    print(f"--- {path.name}")
    print(f"    段落 {len(paras)}，其中首行缩进 {indents}，图片 {images}")
    print(f"    字体组合：{sorted(styles, key=lambda s: (str(s[0]), s[1] or 0))}")
    print(f"    AI 痕迹：{'无' if not hits else '发现 ' + '、'.join(hits)}")
    return not hits


if __name__ == "__main__":
    root = Path(sys.argv[1])
    ok = True
    for file in sorted(root.glob("*.docx")):
        ok = check(file) and ok
    sys.exit(0 if ok else 1)
