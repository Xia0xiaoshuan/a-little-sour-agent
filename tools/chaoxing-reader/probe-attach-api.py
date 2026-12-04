"""探针：用页面内的 fetch 试探 ananas 对象接口，找出附件真实下载地址。

只读。用法：python probe-attach-api.py
"""
import json
import os
import pathlib
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
OBJECT_ID = "a4b885272207cab10b46e360b70fc592"   # ICO提取实验.docx


def emit(**item):
    print(json.dumps(item, ensure_ascii=False), flush=True)


def campus(url):
    return urlsplit(url).scheme == "https" and (urlsplit(url).hostname or "").endswith(".chaoxing.com")


def frame_for(page, fragment):
    for _ in range(60):
        for frame in page.frames:
            if fragment in urlsplit(frame.url).path and campus(frame.url):
                return frame
        page.wait_for_timeout(200)
    raise ValueError("页面未加载")


CANDIDATES = [
    "https://mooc1.chaoxing.com/ananas/status/" + OBJECT_ID,
    "https://p.ananas.chaoxing.com/status/" + OBJECT_ID,
    "https://mooc1.chaoxing.com/ananas/object/" + OBJECT_ID,
    "https://mooc1.chaoxing.com/ananas/download/" + OBJECT_ID,
    "https://p.ananas.chaoxing.com/download/" + OBJECT_ID,
]

PROBE = """async (urls) => {
    const out = [];
    for (const url of urls) {
        try {
            const response = await fetch(url, {credentials: 'include'});
            const text = await response.text();
            out.push({url: url, status: response.status,
                      type: response.headers.get('content-type'),
                      body: text.slice(0, 400)});
        } catch (error) {
            out.push({url: url, error: String(error).slice(0, 120)});
        }
    }
    return out;
}"""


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
            page.goto("https://i.chaoxing.com/", wait_until="domcontentloaded")
            emit(where=page.url)
            for result in page.evaluate(PROBE, CANDIDATES):
                emit(**result)
        finally:
            page.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        emit(warning=str(exc))
        raise SystemExit(1)
