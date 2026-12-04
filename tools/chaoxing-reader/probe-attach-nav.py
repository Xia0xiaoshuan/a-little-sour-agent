"""探针：直接导航到候选接口，看返回什么。只读。"""
import json
import os
import pathlib
import sys

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
OBJECT_ID = "a4b885272207cab10b46e360b70fc592"

CANDIDATES = [
    "https://mooc1.chaoxing.com/ananas/status/" + OBJECT_ID,
    "https://p.ananas.chaoxing.com/status/" + OBJECT_ID,
    "https://mooc1.chaoxing.com/ananas/object/" + OBJECT_ID,
]


def emit(**item):
    print(json.dumps(item, ensure_ascii=False), flush=True)


def main():
    with sync_playwright() as pw:
        try:
            port = int((PROFILE / "DevToolsActivePort").read_text().splitlines()[0])
            browser = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port), timeout=2000)
            context = browser.contexts[0]
            owned = False
        except Exception:
            context = pw.chromium.launch_persistent_context(str(PROFILE), channel="msedge", headless=True)
            owned = True
        page = context.new_page()
        try:
            page.goto("https://mooc1.chaoxing.com/", wait_until="domcontentloaded", timeout=20000)
            for url in CANDIDATES:
                try:
                    response = page.goto(url, wait_until="domcontentloaded", timeout=20000)
                    body = ""
                    try:
                        body = page.evaluate("()=>document.body?document.body.innerText.slice(0,400):''")
                    except Exception:
                        pass
                    emit(url=url, status=response.status if response else None,
                         final=page.url,
                         type=response.headers.get("content-type") if response else None,
                         body=body)
                except Exception as exc:
                    emit(url=url, error=str(exc)[:140])
        finally:
            page.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        emit(warning=str(exc))
        sys.exit(1)
