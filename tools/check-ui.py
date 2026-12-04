"""在真实 Edge 里打开工作台，逐个界面截图，验证「只剩五个界面」。

界面只有这五个，别的一个都不该显示：
  1 对话（chat）      2 多智能体（agents）  3 工作树（runs）   4 任务进程（processes）
  5 模型切换（顶栏那颗按钮随时可按，不占一页）

用法：python check-ui.py <端口> <截图输出目录>
"""
import sys
from pathlib import Path

from playwright.sync_api import sync_playwright

# 前四个是导航页，第五个是顶栏按钮：点法不同，但都算「一个界面」。
PAGES = ["对话", "多智能体", "工作树", "任务进程"]
TABS = ["对话", "多智能体", "工作树", "任务进程", "模型切换"]
# 已经从界面撤掉的入口：出现在「对话」页就算问题（别的页面上，「学习通作业回路」这类
# 是工作树数据本身的名字，不算漏出来的旧界面）。
GONE = ["学习通", "工作区", "定时任务", "学到的偏好", "已掌握的用法", "插件健康", "人设", "工作流库"]


def main(port, out_dir):
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    problems = []
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        console = []
        page.on("console", lambda msg: console.append(f"[{msg.type}] {msg.text}"[:300])
                if msg.type in ("error", "warning") else None)
        page.on("pageerror", lambda err: console.append("[pageerror] " + str(err)[:300]))
        page.goto(f"http://127.0.0.1:{port}/", wait_until="domcontentloaded")
        page.wait_for_timeout(2500)
        page.screenshot(path=str(out / "00-home.png"))

        # ---- 导航：必须正好是这四页 ------------------------------------------------
        nav = page.locator("nav[aria-label='助理导航'] button")
        labels = [nav.nth(i).inner_text().strip() for i in range(nav.count())]
        print("导航项: " + " / ".join(labels))
        if labels != PAGES:
            problems.append("导航应当正好是 " + " / ".join(PAGES) + "，实际是 " + " / ".join(labels))
        # 老「配置」页里的标签栏应当整个消失
        if page.get_by_role("tab").count():
            problems.append("页面上还有标签栏（role=tab）：说明旧的配置页没撤干净")

        # ---- 逐个界面点开、截图、看有没有真的渲染出来 ------------------------------
        for index, tab in enumerate(TABS):
            if tab == "模型切换":
                # 第五个界面：顶栏按钮 → 弹窗
                try:
                    page.get_by_role("button", name="模型切换").first.click(timeout=6000)
                except Exception:
                    problems.append("点不到顶栏的「模型切换」按钮")
                    continue
                page.wait_for_timeout(800)
                page.screenshot(path=str(out / f"{20 + index}-surface-{index}.png"), full_page=True)
                dialog = page.locator("dialog[open]")
                if not dialog.count():
                    problems.append("「模型切换」没有打开弹窗")
                else:
                    text = dialog.first.inner_text()
                    for mark in ["用哪个模型", "访问模式"]:
                        if mark not in text:
                            problems.append("模型切换弹窗缺少：" + mark)
                    print(f"界面 {tab}: 弹窗 {len(text)} 字")
                    page.keyboard.press("Escape")
                    page.wait_for_timeout(500)
                    if page.locator("dialog[open]").count():
                        problems.append("「模型切换」按 Esc 关不掉")
                continue

            try:
                page.get_by_role("button", name=tab).first.click(timeout=6000)
            except Exception:
                problems.append("点不到导航：" + tab)
                continue
            page.wait_for_timeout(1200)
            page.screenshot(path=str(out / f"{20 + index}-surface-{index}.png"), full_page=True)
            text = page.locator("body").inner_text()
            if len(text) < 40:
                problems.append(tab + " 页面几乎是空的（正文 " + str(len(text)) + " 字）")
            if "正在读取配置" in text:
                problems.append(tab + " 一直停在加载中")
            # 每页内部是自滚动的容器：再截一张滚到底的，确认下半部分（运行卡片等）也在
            page.locator(".collection").first.evaluate("el => el.scrollTop = el.scrollHeight") \
                if page.locator(".collection").count() else None
            page.wait_for_timeout(400)
            page.screenshot(path=str(out / f"{20 + index}-surface-{index}-bottom.png"))
            print(f"界面 {tab}: 正文 {len(text)} 字")

        # ---- 每一页各自该有的东西（缺了说明这块没接上后端） ------------------------
        page.get_by_role("button", name="对话").first.click()
        page.wait_for_timeout(1000)
        chat = page.locator("body").inner_text()
        for mark in ["历史对话", "快捷开始"]:
            if mark not in chat:
                problems.append("对话界面缺少：" + mark)
        for gone in GONE:
            if gone in chat:
                problems.append("对话界面上还能看到已撤掉的「" + gone + "」")
        page.screenshot(path=str(out / "40-chat.png"))

        page.get_by_role("button", name="多智能体").first.click()
        page.wait_for_timeout(1500)
        agents = page.locator("body").inner_text()
        for mark in ["当前对话使用的角色", "派活进度", "智能体（", "角色（"]:
            if mark not in agents:
                problems.append("多智能体界面缺少：" + mark)
        if "无法连接" in agents or "请求失败" in agents:
            problems.append("多智能体界面读不到后端的智能体清单：" + agents[:160].replace("\n", " "))

        page.get_by_role("button", name="工作树").first.click()
        page.wait_for_timeout(1500)
        runs = page.locator("body").inner_text()
        for mark in ["开始一条新任务", "homework-loop", "qq-reply-loop", "学习通作业回路"]:
            if mark not in runs:
                problems.append("工作树界面缺少：" + mark)

        page.get_by_role("button", name="任务进程").first.click()
        page.wait_for_timeout(1500)
        procs = page.locator("body").inner_text()
        for mark in ["正在生成的回合", "工作树驱动器", "后台 / 定时任务", "等你确认的事"]:
            if mark not in procs:
                problems.append("任务进程界面缺少：" + mark)

        # ---- 回对话页：输入框和审批区容器都得在 -----------------------------------
        page.get_by_role("button", name="对话").first.click()
        page.wait_for_timeout(1200)
        if not page.locator("#message-input").count():
            problems.append("对话页找不到输入框（#message-input）")
        page.screenshot(path=str(out / "45-chat-final.png"))
        browser.close()

    print("问题：" + ("无" if not problems else "；".join(problems)))
    if console:
        print("浏览器控制台：")
        for line in console[:12]:
            print("  " + line)
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "ui-shots"))
