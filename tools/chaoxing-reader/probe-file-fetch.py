# -*- coding: utf-8 -*-
"""探针：拿到附件 status JSON 后，试不同的请求方式把文件取下来。

status 接口已经通了，卡的是一跳：签名下载地址（cldisk）返回 403。
这里打印完整 JSON，并逐一试 Referer、User-Agent、http/https 的组合，
把每种方式的响应码和内容长度都记下来。
"""
from __future__ import annotations

import json
import os
import pathlib
import sys
from urllib.parse import urlsplit, unquote

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0")


def emit(**item):
    print(json.dumps(item, ensure_ascii=False), flush=True)


def campus(url: str) -> bool:
    parts = urlsplit(url)
    return parts.scheme == "https" and (parts.hostname or "").endswith(".chaoxing.com")


def frame_for(page, fragment):
    for _ in range(60):
        for frame in page.frames:
            if fragment in urlsplit(frame.url).path and campus(frame.url):
                return frame
        page.wait_for_timeout(200)
    raise RuntimeError("页面未加载")


def main(course, keyword):
    with sync_playwright() as pw:
        try:
            port = int((PROFILE / "DevToolsActivePort").read_text().splitlines()[0])
            browser = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port), timeout=2000)
            context = browser.contexts[0]
            owned = False
        except Exception:
            context = pw.chromium.launch_persistent_context(
                str(PROFILE), channel="msedge", headless=False,
                viewport={"width": 1440, "height": 900})
            owned = True

        home = context.new_page()
        home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded", timeout=90000)
        home.get_by_text("课程", exact=True).first.click(timeout=20000)
        frame = frame_for(home, "/visit/interaction")
        frame.locator("li.course h3 a").first.wait_for(timeout=20000)
        cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
            "els=>els.map(e=>[e.innerText.trim(), e.href])")
        target = next(u for n, u in cards if n == course and campus(u))
        page = context.new_page()
        page.goto(target, wait_until="domcontentloaded", timeout=90000)
        page.wait_for_timeout(2000)
        page.get_by_text("作业", exact=True).first.click(timeout=20000)
        lf = frame_for(page, "/work/list")
        lf.locator("li[data]").first.wait_for(timeout=20000)
        links = lf.locator("li[data]").evaluate_all("""els=>els.map(e=>{
            try{const u=new URL(e.getAttribute('data'), location.href);
                return {href:u.href, title:(e.innerText||'').split('\\n')[0].slice(0,60)}}
            catch{return null}}).filter(Boolean)""")
        pick = next(x for x in links if keyword in x["title"])
        emit(opened=pick["title"])

        detail = context.new_page()
        detail.goto(pick["href"], wait_until="domcontentloaded", timeout=40000)
        detail.wait_for_timeout(3000)
        oid = None
        for f in detail.frames:
            try:
                oid = f.evaluate("()=>{const e=document.querySelector('[class*=attach][data]');"
                                 "return e?e.getAttribute('data'):null}")
            except Exception:
                continue
            if oid:
                break
        if not oid:
            emit(warning="没有找到附件对象 id")
            return 2
        emit(objectid=oid)

        resp = context.request.get(f"https://mooc1.chaoxing.com/ananas/status/{oid}",
                                   headers={"Referer": pick["href"]}, timeout=30000)
        info = json.loads(resp.body().decode("utf-8", errors="replace"))
        emit(status_json=info)
        url = info.get("download", "")
        if not url:
            return 3
        emit(download_url=url[:160])

        tries = [
            ("plain", url, {}),
            ("referer-mooc", url, {"Referer": "https://mooc1.chaoxing.com/"}),
            ("ua", url, {"User-Agent": UA}),
            ("referer+ua", url, {"Referer": pick["href"], "User-Agent": UA}),
            ("https", url.replace("http://", "https://", 1),
             {"Referer": pick["href"], "User-Agent": UA}),
        ]
        for label, u, headers in tries:
            try:
                r = context.request.get(u, headers=headers, timeout=60000)
                body = r.body()
                emit(try_=label, status=r.status, size=len(body),
                     ctype=r.headers.get("content-type", "")[:50],
                     head=body[:80].decode("utf-8", errors="replace") if len(body) < 400 else "")
            except Exception as exc:
                emit(try_=label, err=type(exc).__name__, detail=str(exc)[:90])

        detail.close()
        page.close()
        home.close()
        if owned:
            context.close()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "信息安全导论",
                  sys.argv[2] if len(sys.argv) > 2 else "实验五"))
