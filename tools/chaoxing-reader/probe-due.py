# -*- coding: utf-8 -*-
"""探针：把某门课作业列表里每一行的原始文本打出来，看清"截止时间"到底怎么写的。

reader.js 已经会取截止时间，但它的正则要求「截止时间：YYYY-MM-DD HH:MM」这类形态。
如果真实页面写法不同（只有日期、或"剩 3 天"、或根本没显示），就取不到。
这个探针只读，不点任何提交。
"""
from __future__ import annotations

import json
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

import pathlib
import os

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"


def emit(**item):
    print(json.dumps(item, ensure_ascii=False), flush=True)


def campus(url):
    parts = urlsplit(url)
    return parts.scheme == "https" and (parts.hostname or "").endswith(".chaoxing.com")


def frame_for(page, fragment):
    for _ in range(60):
        for frame in page.frames:
            if fragment in urlsplit(frame.url).path and campus(frame.url):
                return frame
        page.wait_for_timeout(200)
    raise RuntimeError("页面未加载或登录已失效")


def main(course_name):
    with sync_playwright() as pw:
        try:
            port = int((PROFILE / "DevToolsActivePort").read_text().splitlines()[0])
            browser = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port), timeout=2000)
            context = browser.contexts[0]
        except Exception:
            context = pw.chromium.launch_persistent_context(
                str(PROFILE), channel="msedge", headless=True)

        home = context.new_page()
        home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded", timeout=90000)
        home.get_by_text("课程", exact=True).first.click(timeout=20000)
        frame = frame_for(home, "/visit/interaction")
        frame.locator("li.course h3 a").first.wait_for(timeout=20000)
        cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
            "els=>els.map(e=>[e.innerText.trim(), e.href])")
        target = next((u for n, u in cards if n == course_name and campus(u)), None)
        if not target:
            emit(error="找不到课程", courses=[n for n, _ in cards][:10])
            return 2

        page = context.new_page()
        page.goto(target, wait_until="domcontentloaded", timeout=90000)
        page.wait_for_timeout(2000)
        page.get_by_text("作业", exact=True).first.click(timeout=20000)
        listing = frame_for(page, "/work/list")
        listing.locator("li[data]").first.wait_for(timeout=20000)

        rows = listing.locator("li[data]").evaluate_all("""els=>els.map(e=>{
            const t=(e.innerText||'').replace(/\\s+/g,' ').trim();
            const st=e.querySelector('.status')?.textContent?.trim()||'';
            return {text:t.slice(0,220), status:st};
        })""")
        emit(course=course_name, rows=len(rows))
        for row in rows:
            emit(**row)

        # 页面里所有含"截止/结束/剩余"的片段，看看有没有别的写法
        hints = listing.evaluate("""()=>{
            const out=[];
            document.querySelectorAll('*').forEach(el=>{
                if(el.children.length) return;
                const t=(el.textContent||'').trim();
                if(/截止|结束时间|剩余|天前|已过期|待交/.test(t) && t.length<60) out.push(t);
            });
            return [...new Set(out)].slice(0,20);
        }""")
        emit(hints=hints)

        # 列表页没有截止时间，那详情页有没有？打开第一条看
        try:
            first = listing.locator("li[data]").first
            href = first.evaluate("e=>{try{return new URL(e.getAttribute('data'), location.href).href}catch{return null}}")
            emit(detail_href=href[:120] if href else None)
            if href:
                detail = context.new_page()
                detail.goto(href, wait_until="domcontentloaded", timeout=60000)
                detail.wait_for_timeout(3500)
                found = []
                for item in detail.frames:
                    try:
                        batch = item.evaluate("""()=>{
                            const out=[];
                            document.querySelectorAll('*').forEach(el=>{
                                if(el.children.length) return;
                                const t=(el.textContent||'').trim();
                                if(/截止|结束时间|剩余|到期|deadline/i.test(t) && t.length<80) out.push(t);
                            });
                            return [...new Set(out)].slice(0,10);
                        }""")
                    except Exception:
                        continue
                    found.extend(batch)
                emit(detail_due_hints=found[:10])
                detail.close()
        except Exception as exc:
            emit(detail_error=type(exc).__name__)
        page.close()
        home.close()
        try:
            context.close()
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "数据库系统原理及安全"))
