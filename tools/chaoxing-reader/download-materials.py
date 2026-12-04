# -*- coding: utf-8 -*-
"""Download a course's 资料 (course materials) using the real downloadData endpoint.

The course 资料 frame lists files whose "下载" link points at
    https://mooc1.chaoxing.com/coursedata/downloadData?dataId=...&classId=...&cpi=...&courseId=...&ut=s
which is a normal https URL carrying the session cookie, so Playwright's
download API can fetch it.

Usage:
    python download-materials.py "课程名" [--list] [--match 实验]
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parent
PROFILE = Path.home() / "AppData/Local/SPF-LifeTwin/coursework-browser"
OUT = HERE.parent.parent / "作业交付" / "_资料"
HOME = "https://mooc2-ans.chaoxing.com/mooc2-ans/mycourse/stu"


def emit(**kw):
    print(json.dumps(kw, ensure_ascii=False), flush=True)


def campus(url):
    parts = urlsplit(url)
    return parts.scheme == "https" and (parts.hostname or "").endswith(".chaoxing.com")


def frame_for(page, fragment):
    for _ in range(60):
        for frame in page.frames:
            if fragment in urlsplit(frame.url).path and campus(frame.url):
                return frame
        page.wait_for_timeout(200)
    return None


def open_course(context, name):
    """Navigate i.chaoxing.com -> 课程 -> the course card; return its page."""
    home = context.new_page()
    home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded", timeout=90000)
    home.get_by_text("课程", exact=True).first.click(timeout=20000)
    frame = frame_for(home, "/visit/interaction")
    frame.locator("li.course h3 a").first.wait_for(timeout=20000)
    cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
        "els=>els.map(e=>[e.innerText.trim(), e.href])")
    target = [(n, u) for n, u in cards if campus(u) and n == name]
    if not target:
        raise SystemExit("course not found: " + name)
    page = context.new_page()
    page.goto(target[0][1], wait_until="domcontentloaded", timeout=90000)
    page.wait_for_timeout(2500)
    return page


def open_materials(page, into=""):
    for label in ("资料", "课程资料", "共享资料"):
        try:
            page.get_by_text(label, exact=True).first.click(timeout=8000)
            page.wait_for_timeout(5000)
            emit(clicked=label, frames=len(page.frames),
                 urls=[urlsplit(f.url).path for f in page.frames])
            if into:
                for f in page.frames:
                    if not f.url or "stu-datalist" not in f.url:
                        continue
                    try:
                        f.get_by_text(into, exact=False).first.click(timeout=8000)
                        page.wait_for_timeout(5000)
                        emit(into=into)
                    except Exception as exc:
                        emit(intoFail=type(exc).__name__)
            return True
        except Exception:
            continue
    emit(error="资料 tab not clickable", urls=[urlsplit(f.url).path for f in page.frames])
    return False


def collect(page):
    """Pair each file name with the 下载 link that follows it (div list, no <tr>)."""
    rows = []
    for f in page.frames:
        if not f.url or "stu-datalist" not in f.url:
            continue
        try:
            pairs = f.evaluate(
                """()=>{
                    const out=[];
                    let lastName='';
                    document.querySelectorAll('a').forEach(a=>{
                        const t=(a.innerText||'').trim();
                        if(!t) return;
                        const href=a.getAttribute('href')||'';
                        if(t==='下载'){
                            if(lastName) out.push({name:lastName, href:(href.indexOf('http')===0)?href:''});
                            return;
                        }
                        if(t==='保存到云盘') return;
                        lastName=t;
                    });
                    return out;
                }"""
            )
        except Exception as exc:
            emit(frame=urlsplit(f.url).path[:48], evalErr=str(exc)[:120])
            continue
        emit(frame=urlsplit(f.url).path[:48], pairs=len(pairs))
        rows.extend(pairs)
    return rows


def main() -> int:
    course = sys.argv[1]
    flags = sys.argv[2:]
    only_list = "--list" in flags
    match = ""
    if "--match" in flags:
        match = flags[flags.index("--match") + 1]

    OUT.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as p:
        try:
            port = int((PROFILE / "DevToolsActivePort").read_text().splitlines()[0])
            browser = p.chromium.connect_over_cdp("http://127.0.0.1:" + str(port), timeout=2000)
            ctx = browser.contexts[0]
            owned = False
        except Exception:
            ctx = p.chromium.launch_persistent_context(
                str(PROFILE), channel="msedge", headless=False, accept_downloads=True,
                viewport={"width": 1440, "height": 900},
            )
            owned = True
        try:
            page = open_course(ctx, course)
            if not open_materials(page):
                emit(error="资料 tab not found")
                return 2
            rows = collect(page)
            emit(files=len(rows))
            saved = 0
            for row in rows:
                if match and match not in row["row"]:
                    continue
                if not row["href"]:
                    emit(skip=row["name"][:60], why="no https download url")
                    continue
                if only_list:
                    emit(would_download=row["name"][:60], href=row["href"])
                    continue
                safe = row["name"].replace("/", "_").replace("\\", "_").strip()[:80] or "file"
                target = OUT / safe
                if target.exists() and target.stat().st_size > 0:
                    emit(already=str(target.name), size=target.stat().st_size)
                    saved += 1
                    continue
                try:
                    with page.expect_download(timeout=120000) as dl:
                        page.evaluate(
                            "url=>{const a=document.createElement('a');a.href=url;a.download='';"
                            "document.body.appendChild(a);a.click();a.remove();}",
                            row["href"],
                        )
                    d = dl.value
                    d.save_as(str(target))
                    emit(ok=str(target.name), size=target.stat().st_size)
                    saved += 1
                except Exception as exc:
                    emit(fail=row["name"][:60], err=type(exc).__name__, detail=str(exc)[:140])
            emit(saved=saved)
            return 0
        finally:
            for pg in ctx.pages:
                if pg.url.startswith("https://mooc2-ans") or "mooc1" in pg.url:
                    try:
                        pg.close()
                    except Exception:
                        pass
            if owned:
                ctx.close()


if __name__ == "__main__":
    sys.exit(main())
