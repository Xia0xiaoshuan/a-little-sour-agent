# -*- coding: utf-8 -*-
"""下载学习通作业的附件（模板、指导书、数据文件）。

关键发现：附件节点只带一个对象 id，
    https://mooc1.chaoxing.com/ananas/status/<对象id>
在带上登录 Cookie 和 Referer 后会返回 200 和一段 JSON，里面的 download 字段
就是真实文件地址（d0.cldisk.com 的签名链接，可直接下载）。
之前几轮之所以失败，是直接请求时没带 Referer，被 403 挡掉。

只读：只打开作业详情页和附件，不提交任何内容。
用法：python download-attachments.py <课程名> [课程名 ...]
"""
from __future__ import annotations

import json
import os
import pathlib
import re
import sys
from urllib.parse import urlsplit, unquote

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
# 输出目录跟着仓库走，不写死某台机器的绝对路径。
# 想放到别处就设 LIFETWIN_DELIVERABLES。
REPO = pathlib.Path(__file__).resolve().parents[2]
OUT = pathlib.Path(os.environ.get("LIFETWIN_DELIVERABLES", REPO / "作业交付")) / "_附件"
STATUS = "https://mooc1.chaoxing.com/ananas/status/{oid}"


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


def course_url(context, name):
    home = context.new_page()
    try:
        home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded", timeout=90000)
        home.get_by_text("课程", exact=True).first.click(timeout=20000)
        frame = frame_for(home, "/visit/interaction")
        frame.locator("li.course h3 a").first.wait_for(timeout=20000)
        cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
            "els=>els.map(e=>[e.innerText.trim(), e.href])")
        for title, url in cards:
            if campus(url) and title == name:
                return url
        return None
    finally:
        home.close()


def assignment_links(context, url):
    page = context.new_page()
    try:
        page.goto(url, wait_until="domcontentloaded", timeout=90000)
        page.wait_for_timeout(2000)
        page.get_by_text("作业", exact=True).first.click(timeout=20000)
        frame = frame_for(page, "/work/list")
        frame.locator("li[data]").first.wait_for(timeout=20000)
        return frame.locator("li[data]").evaluate_all("""els=>els.map(e=>{
            try{const u=new URL(e.getAttribute('data'), location.href);
                return {href:u.href, title:(e.innerText||'').split('\\n')[0].slice(0,60)}}
            catch{return null}}).filter(Boolean)""")
    finally:
        page.close()


def attach_ids(page):
    out = []
    for frame in page.frames:
        try:
            batch = frame.evaluate("""()=>Array.from(
                document.querySelectorAll('[class*=attach][data]')).map(e=>({
                    oid:e.getAttribute('data'),
                    text:(e.innerText||'').replace(/\\s+/g,' ').trim().slice(0,90)
                })).filter(x=>x.oid)""")
        except Exception:
            continue
        out.extend(batch)
    return out


def safe_name(text: str, fallback: str) -> str:
    name = text.split(" ")[0].strip()
    name = re.sub(r'[\\/:*?"<>|]', "_", name)
    if not name or len(name) < 3:
        name = fallback
    return name[:110]


def download(context, oid, referer, label):
    resp = context.request.get(STATUS.format(oid=oid),
                               headers={"Referer": referer, "Accept": "*/*"}, timeout=30000)
    if resp.status != 200:
        return {"oid": oid, "err": f"status {resp.status}"}
    info = json.loads(resp.body().decode("utf-8", errors="replace"))
    url = info.get("download") or info.get("url") or ""
    filename = unquote(info.get("filename") or info.get("name") or "")
    if not url:
        return {"oid": oid, "err": "no download field", "keys": list(info)}
    if url.startswith("//"):
        url = "https:" + url
    name = safe_name(filename, label or oid) if filename else (label or oid)
    target = OUT / name
    if target.exists() and target.stat().st_size > 0:
        return {"oid": oid, "already": target.name, "size": target.stat().st_size}
    got = context.request.get(
        url,
        headers={"Referer": "https://mooc1.chaoxing.com/", "Accept": "*/*"},
        timeout=180000,
    )
    if got.status != 200:
        return {"oid": oid, "err": f"file status {got.status}"}
    body = got.body()
    expect = info.get("length")
    if isinstance(expect, int) and expect != len(body):
        return {"oid": oid, "err": "size mismatch", "got": len(body), "expect": expect}
    OUT.mkdir(parents=True, exist_ok=True)
    target.write_bytes(body)
    return {"oid": oid, "saved": target.name, "size": len(body), "was": filename}


def main(courses):
    OUT.mkdir(parents=True, exist_ok=True)
    saved = 0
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

        for course in courses:
            emit(course=course)
            url = course_url(context, course)
            if not url:
                emit(warning="找不到课程", course=course)
                continue
            links = assignment_links(context, url)
            emit(assignments=len(links))
            for item in links:
                page = context.new_page()
                try:
                    page.goto(item["href"], wait_until="domcontentloaded", timeout=40000)
                    page.wait_for_timeout(2500)
                    nodes = attach_ids(page)
                except Exception as exc:
                    emit(title=item["title"], err=type(exc).__name__)
                    continue
                finally:
                    page.close()
                if not nodes:
                    continue
                emit(title=item["title"], attachments=len(nodes))
                for node in nodes:
                    result = download(context, node["oid"], item["href"], node["text"])
                    result["assignment"] = item["title"]
                    if result.get("saved") or result.get("already"):
                        saved += 1
                    emit(**result)

        if owned:
            context.close()
    emit(total_saved=saved)
    return 0


if __name__ == "__main__":
    targets = sys.argv[1:] or ["信息安全导论"]
    sys.exit(main(targets))
