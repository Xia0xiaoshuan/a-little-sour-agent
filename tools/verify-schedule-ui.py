"""端到端验证定时任务结果推送：建任务 → 立即运行 → 界面是否弹出提示。

用法：python verify-schedule-ui.py <端口>
"""
import json
import sys
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

PORT = int(sys.argv[1])
BASE = f"http://127.0.0.1:{PORT}"
SHOTS = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("ui-shots")


def call(path, body=None):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    request = urllib.request.Request(BASE + path, data=data, method="POST" if data else "GET",
                                     headers={"Content-Type": "application/json; charset=utf-8",
                                              "Origin": BASE})
    with urllib.request.urlopen(request, timeout=600) as response:
        return json.loads(response.read().decode("utf-8"))


SHOTS.mkdir(parents=True, exist_ok=True)

# 清掉同名旧任务，避免干扰
for job in call("/api/admin/schedules"):
    if job["name"] == "推送验证":
        call("/api/admin/schedules", {"action": "remove", "id": job["id"]})

problem = []
with sync_playwright() as pw:
    browser = pw.chromium.launch(channel="msedge", headless=True)
    page = browser.new_page(viewport={"width": 1440, "height": 900})
    page.goto(BASE + "/", wait_until="domcontentloaded")
    page.wait_for_timeout(2500)
    page.screenshot(path=str(SHOTS / "60-before.png"))

    # 对话页就是推送落地的地方，保持在这一页
    page.get_by_role("button", name="对话").first.click()
    page.wait_for_timeout(1000)

    created = [j for j in call("/api/admin/schedules", {
        "action": "add", "name": "推送验证", "role": "assistant", "everyMinutes": 60,
        "dailyAt": "", "allowedTools": [],
        "prompt": "用一句话说出当前工作区根目录有几个条目。",
    }) if j["name"] == "推送验证"]
    if not created:
        problem.append("没能创建定时任务")
    else:
        job = created[0]
        print(f"已建任务 {job['id']}，立即运行…")
        call("/api/admin/schedules", {"action": "run", "id": job["id"]})

        # 界面每 5 秒轮询一次，等它自己发现 lastRun 变化
        seen = ""
        for attempt in range(12):
            page.wait_for_timeout(1500)
            text = page.locator("body").inner_text()
            if "定时任务「推送验证」已运行" in text:
                seen = text
                break
        page.screenshot(path=str(SHOTS / "61-after.png"))
        if seen:
            line = [l for l in seen.splitlines() if "定时任务「推送验证」已运行" in l][0]
            print("界面已弹出提示：" + line[:120])
        else:
            problem.append("等了 18 秒，界面都没有出现定时任务通知")
        call("/api/admin/schedules", {"action": "remove", "id": job["id"]})

    browser.close()

print("问题：" + ("无" if not problem else "；".join(problem)))
sys.exit(0 if not problem else 1)
