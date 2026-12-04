# -*- coding: utf-8 -*-
"""探针：找出作业附件真正的下载地址。

前几轮的结论是「点开附件只会跳预览、拿不到文件」。这一轮换方法：
不再猜接口，而是在打开作业详情页后挂上网络监听，点击附件元素，
把期间所有响应的 URL、状态码、Content-Type 和长度都记下来，
再对可疑地址用浏览器上下文（带 Cookie 和 Referer）复取一次。

只读：不提交、不改动任何作业内容。
用法：python probe-attach-download.py <课程名> [作业名关键字]
"""
from __future__ import annotations

import json
import os
import pathlib
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
DOC_HINT = (".doc", ".docx", ".pdf", ".zip", ".ppt", ".pptx", ".xls", ".xlsx", ".txt")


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
    raise RuntimeError("页面未加载或登录已失效")


def open_course(context, name):
    home = context.new_page()
    home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded", timeout=90000)
    home.get_by_text("课程", exact=True).first.click(timeout=20000)
    frame = frame_for(home, "/visit/interaction")
    frame.locator("li.course h3 a").first.wait_for(timeout=20000)
    cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
        "els=>els.map(e=>[e.innerText.trim(), e.href])")
    hit = [(n, u) for n, u in cards if campus(u) and n == name]
    if not hit:
        raise RuntimeError("找不到课程：" + name)
    page = context.new_page()
    page.goto(hit[0][1], wait_until="domcontentloaded", timeout=90000)
    page.wait_for_timeout(2500)
    return page


def assignment_links(page):
    page.get_by_text("作业", exact=True).first.click(timeout=20000)
    frame = frame_for(page, "/work/list")
    frame.locator("li[data]").first.wait_for(timeout=20000)
    return frame.locator("li[data]").evaluate_all("""els=>els.map(e=>{
        try{const u=new URL(e.getAttribute('data'), location.href);
            return {href:u.href, title:(e.innerText||'').split('\\n')[0].slice(0,50)}}
        catch{return null}}).filter(Boolean)""")


def attach_nodes(page):
    out = []
    for frame in page.frames:
        try:
            batch = frame.evaluate("""()=>Array.from(
                document.querySelectorAll('[class*=attach],[onclick*=viewAttach]')).map(e=>({
                    tag:e.tagName, cls:(e.className||'').toString().slice(0,60),
                    data:e.getAttribute('data')||'',
                    text:(e.innerText||'').trim().slice(0,80),
                    onclick:(e.getAttribute('onclick')||'').slice(0,120)
                })).filter(x=>x.data||x.text)""")
        except Exception:
            continue
        for item in batch:
            item["frame"] = urlsplit(frame.url).path
        out.extend(batch)
    return out


def probe(context, page, base_url, oid):
    urls = [
        f"https://mooc1.chaoxing.com/ananas/status/{oid}",
        f"https://p.ananas.chaoxing.com/status/{oid}",
        f"https://mooc1.chaoxing.com/ananas/object/{oid}",
        f"https://mooc1.chaoxing.com/ananas/edit/task/object/{oid}",
        f"https://mooc1.chaoxing.com/mooc-ans/ananas/status/{oid}",
    ]
    headers = {"Referer": base_url, "Accept": "*/*"}
    for url in urls:
        try:
            resp = context.request.get(url, headers=headers, timeout=20000)
            body = resp.body()
            head = body[:180]
            emit(url=url, status=resp.status,
                 ctype=resp.headers.get("content-type", ""), size=len(body),
                 head=head.decode("utf-8", errors="replace"))
        except Exception as exc:
            emit(url=url, err=type(exc).__name__, detail=str(exc)[:100])


def main(course: str, keyword: str) -> int:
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

        page = open_course(context, course)
        try:
            links = assignment_links(page)
            pick = next((x for x in links if keyword and keyword in x["title"]), None)
            if pick is None:
                emit(assignments=[x["title"] for x in links[:12]])
                emit(warning="没匹配到作业名，请带关键字重试")
                return 2
            emit(opened=pick["title"], url=pick["href"])

            detail = context.new_page()
            seen = []
            detail.on("response", lambda r: seen.append({
                "url": r.url[:220], "status": r.status,
                "ctype": (r.headers or {}).get("content-type", "")[:60],
            }))
            detail.goto(pick["href"], wait_until="domcontentloaded", timeout=30000)
            detail.wait_for_timeout(4000)

            nodes = attach_nodes(detail)
            emit(attach_nodes=nodes[:8])

            target = next((n for n in nodes if n.get("data")), None)
            if target is None:
                emit(warning="页面上没有带对象 id 的附件节点")
                return 3

            oid = target["data"]
            emit(objectid=oid, node_text=target["text"])

            seen.clear()
            try:
                for frame in detail.frames:
                    try:
                        loc = frame.locator(f'[data="{oid}"]').first
                        if loc.count():
                            loc.click(timeout=6000)
                            break
                    except Exception:
                        continue
            except Exception as exc:
                emit(clickErr=type(exc).__name__)
            detail.wait_for_timeout(6000)
            emit(click_page=detail.url)

            hits = [s for s in seen
                    if "ananas" in s["url"] or any(h in s["url"].lower() for h in DOC_HINT)
                    or any(h in s["ctype"].lower() for h in ("msword", "officedocument",
                                                             "pdf", "octet-stream", "zip"))]
            emit(click_responses=hits[:14])
            emit(total_responses=len(seen))

            probe(context, detail, pick["href"], oid)
            detail.close()
            return 0
        finally:
            page.close()
            if owned:
                context.close()


if __name__ == "__main__":
    name = sys.argv[1] if len(sys.argv) > 1 else "信息安全导论"
    kw = sys.argv[2] if len(sys.argv) > 2 else "实验五"
    sys.exit(main(name, kw))
