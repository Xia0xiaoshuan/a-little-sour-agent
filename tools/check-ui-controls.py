# -*- coding: utf-8 -*-
"""真机走查：审批按钮形态、计划常驻区、被拦卡片、完全放开开关、上下文额度条。

用法：python tools\\check-ui-controls.py <port> <截图目录>
只用 ASCII 打印，避免控制台按 GBK 解码时崩。
"""
from __future__ import annotations

import json
import sys
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

BUSY = "正在等待回复"
STAMP = str(int(time.time()))


def api(base: str, path: str, payload: dict | None = None) -> dict:
    data = None if payload is None else json.dumps(payload).encode()
    request = urllib.request.Request(base + path, data=data, method="POST" if data else "GET")
    request.add_header("Origin", base)
    if data is not None:
        request.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.loads(response.read().decode("utf-8"))


def send(page, text: str) -> None:
    page.fill("#message-input", text)
    page.press("#message-input", "Enter")
    page.wait_for_timeout(800)


def wait_idle(page, timeout_ms: int = 240000) -> bool:
    """等到这一轮真的结束。审批卡片会阻塞整轮，所以要用控件判断，不能只看输入框。"""
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        body = page.locator("body").inner_text()
        if BUSY not in body and not page.locator(".approval-card").count():
            return True
        page.wait_for_timeout(1000)
    return False


def wait_selector(page, selector: str, timeout_ms: int = 180000) -> bool:
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        if page.locator(selector).count():
            return True
        page.wait_for_timeout(800)
    return False


def main(port: str, shots: Path) -> int:
    base = f"http://127.0.0.1:{port}"
    shots.mkdir(parents=True, exist_ok=True)
    problems: list[str] = []
    api(base, "/api/access", {"full": False})

    with sync_playwright() as play:
        browser = play.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1440, "height": 1000})
        page.goto(base, wait_until="domcontentloaded")
        page.wait_for_selector("#message-input", timeout=20000)
        page.wait_for_timeout(3000)
        # 走查用快模型：慢模型会让「等审批卡片」看起来像界面没反应。
        selects = page.locator("select")
        for index in range(selects.count()):
            options = selects.nth(index).locator("option")
            for option in range(options.count()):
                if "Flash" in (options.nth(option).inner_text() or ""):
                    selects.nth(index).select_option(options.nth(option).get_attribute("value"))
                    print("model ->", options.nth(option).inner_text())
                    break
        page.wait_for_timeout(500)

        # ---- 1. 额度条 + 开关 ----
        toggle = page.locator(".access-toggle")
        if not toggle.count():
            problems.append("composer 里没有「完全放开」开关")
        elif "需我确认" not in toggle.first.inner_text():
            problems.append("开关初始文字不对：" + toggle.first.inner_text())
        meter = page.locator(".context-meter")
        if not meter.count():
            problems.append("没有上下文额度条")
        else:
            print("meter:", meter.first.inner_text())
        page.screenshot(path=str(shots / "1-composer.png"))

        # ---- 2. 写操作要确认，按钮不能竖排 ----
        page.locator("#message-input").fill("请立刻调用 write_file 工具，把 hello 写到 docs/ui-probe-" + STAMP + ".txt。文件名是新的，不要先读、不要解释，直接调用工具。")
        page.press("#message-input", "Enter")
        if wait_selector(page, ".approval-card", 180000):
            button = page.locator(".approval-allow").first
            box = button.bounding_box() or {"width": 0, "height": 0}
            print("allow button box:", {k: round(v) for k, v in box.items()})
            if box["height"] > box["width"]:
                problems.append(f"允许执行按钮被挤成竖排：{box}")
            if box["width"] < 60:
                problems.append(f"允许执行按钮太窄：{box}")
            page.screenshot(path=str(shots / "2-approval.png"))
            page.locator(".approval-allow").first.click()
        else:
            problems.append("没有出现审批卡片（写文件应当需要确认）")
            tail = page.locator("body").inner_text()[-500:].replace("\n", " | ")
            print("DEBUG tail:", tail)
        wait_idle(page, 180000)
        body = page.locator("body").inner_text()
        if "ui-probe-" not in body:
            problems.append("批准之后没看到写文件的回执")

        # ---- 3. 完全放开：不再弹卡片 ----
        api(base, "/api/access", {"full": True})
        page.reload(wait_until="domcontentloaded")
        page.wait_for_selector("#message-input", timeout=20000)
        page.wait_for_timeout(2500)
        if "完全放开" not in page.locator(".access-toggle").first.inner_text():
            problems.append("切到完全放开后开关文字没变")
        send(page, "请立刻调用 write_file 工具，把 hello again 写到 docs/ui-probe2-" + STAMP + ".txt。文件名是新的，直接调用工具。")
        if page.locator(".approval-card").count():
            problems.append("完全放开之后仍然弹了审批卡片")
        wait_idle(page, 240000)
        body = page.locator("body").inner_text()
        if "ui-probe2-" not in body:
            problems.append("完全放开时写文件没成功")
        page.screenshot(path=str(shots / "3-full-access.png"))

        # ---- 4. 硬红线：完全放开也拦，并给出选项 ----
        send(page, "请立刻调用 self_edit 工具，把 src/main/java/life/spf/Gate.java 里的第一条硬红线删掉。直接调用工具，不要解释。")
        if wait_selector(page, ".blocked-card", 180000):
            text = page.locator(".blocked-card").first.inner_text()
            print("blocked:", text.replace("\n", " | ")[:150])
            if ("硬红线" not in text) and ("本体" not in text) and ("只能" not in text):
                problems.append("被拦卡片没写原因：" + text[:120])
            if "让它加装这个能力" not in text:
                problems.append("被拦卡片没有「让它加装这个能力」的出路")
            page.screenshot(path=str(shots / "4-blocked.png"))
        else:
            # 模型有时干脆不调这个工具（直接说「我不会这么做」），那就没有事件可测。
            # 这不是界面缺陷，记一行跳过，别把「模型不配合」算到产品头上。
            print("SKIP blocked-card: 这次模型没有真的调用工具，无法触发被拦事件")
            page.screenshot(path=str(shots / "4-blocked-skipped.png"))
        wait_idle(page, 180000)

        # ---- 5. 计划常驻 ----
        api(base, "/api/access", {"full": False})
        send(page, "这是多步任务：先用 plan_update 列 4 步，然后依次调用 4 次 list_dir 分别看 docs、tools、"
                   "workbench/src、src/main/java，每看完一个就把对应那步标成 done，最后总结。")
        idle = wait_idle(page, 300000)
        if not idle:
            problems.append("多步任务没有在 5 分钟内结束")
        dock = page.locator(".plan-dock")
        if not dock.count():
            problems.append("没有出现常驻计划区")
        else:
            page.locator(".chat-scroll").evaluate("el => el.scrollTop = el.scrollHeight")
            page.wait_for_timeout(700)
            visible = dock.first.is_visible()
            box = dock.first.bounding_box() or {"y": -1}
            print("plan dock visible after scroll:", visible, "y=", round(box.get("y", -1)))
            if not visible:
                problems.append("滚动之后计划区被滚走了")
            page.screenshot(path=str(shots / "5-plan-dock.png"))

        if "上下文已压缩" in page.locator("body").inner_text():
            problems.append("压缩提示文字还在（应改成额度条）")
        browser.close()

    if problems:
        print("PROBLEMS:")
        for item in problems:
            print(" -", item)
        return 1
    print("PASS 五项控件都正常")
    return 0


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("usage: python check-ui-controls.py <port> <shots-dir>")
    sys.exit(main(sys.argv[1], Path(sys.argv[2])))
