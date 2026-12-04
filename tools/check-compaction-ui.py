# -*- coding: utf-8 -*-
"""真机验证：一次真实对话里触发上下文压缩，并确认界面把它说出来了。

用法：python tools\check-compaction-ui.py <port> <截图文>
前提：工作台是用较小的 LIFETWIN_CONTEXT_WINDOW 起的（例如 8000），否则一轮对话压不到阈值。
"""
import sys
from pathlib import Path

from playwright.sync_api import sync_playwright

FILES = [
    "src/main/java/life/spf/WorkflowTools.java",
    "src/main/java/life/spf/Memory.java",
    "src/main/java/life/spf/Workbench.java",
    "src/main/java/life/spf/TeamTools.java",
    "src/main/java/life/spf/LifeContext.java",
]

PROMPT = (
    "请按顺序读下面这些文件（每个读前 120 行），一个一个来，每读完一个就用一句话说它负责什么，"
    "全部读完再总结：\n" + "\n".join(FILES)
)


def main(port: str, shot: Path) -> int:
    base = f"http://127.0.0.1:{port}"
    with sync_playwright() as play:
        browser = play.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        page.goto(base, wait_until="domcontentloaded")
        page.wait_for_selector("#message-input", timeout=20000)

        page.fill("#message-input", PROMPT)
        page.press("#message-input", "Enter")

        notice = "上下文已压缩"
        appeared = False
        try:
            page.wait_for_function(
                "text => document.body.innerText.includes(text)",
                arg=notice, timeout=300000)
            appeared = True
        except Exception as exc:                      # noqa: BLE001 - 失败也要截图留证
            print(f"等待压缩提示超时：{type(exc).__name__}")

        shot.parent.mkdir(parents=True, exist_ok=True)
        page.screenshot(path=str(shot), full_page=False)
        body = page.locator("body").inner_text()
        browser.close()

    if appeared:
        line = next((ln for ln in body.splitlines() if notice in ln), notice)
        print(f"PASS 界面上出现了压缩提示：{line.strip()}")
        return 0
    print("FAIL 没有出现压缩提示（截图已保存，可人工核对）")
    print("页面片段：", body[:600].replace("\n", " | "))
    return 1


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("用法：python check-compaction-ui.py <port> <截图路径>")
    sys.exit(main(sys.argv[1], Path(sys.argv[2])))
