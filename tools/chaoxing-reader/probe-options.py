"""探针：客观题的选项到底在不在 DOM 里。只读。"""
import json
import os
import pathlib
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"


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


def main(course_name, keyword):
    with sync_playwright() as pw:
        try:
            port = int((PROFILE / "DevToolsActivePort").read_text().splitlines()[0])
            browser = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port), timeout=2000)
            context = browser.contexts[0]
            owned = False
        except Exception:
            context = pw.chromium.launch_persistent_context(str(PROFILE), channel="msedge", headless=True)
            owned = True
        home = context.new_page()
        try:
            home.goto("https://i.chaoxing.com/", wait_until="domcontentloaded")
            home.get_by_text("课程", exact=True).first.click(timeout=10000)
            frame = frame_for(home, "/visit/interaction")
            frame.locator("li.course h3 a").first.wait_for(timeout=10000)
            cards = frame.locator("li.course[courseid] h3 a").evaluate_all(
                "els=>els.map(e=>[e.innerText.trim(), e.href])")
            target = [(n, u) for n, u in cards if campus(u) and n == course_name]
            if not target:
                emit(warning="找不到课程", courses=[n for n, _ in cards])
                return
            name, url = target[0]
            page = context.new_page()
            try:
                page.goto(url, wait_until="domcontentloaded")
                page.get_by_text("作业", exact=True).first.click(timeout=9000)
                list_frame = frame_for(page, "/work/list")
                list_frame.locator("li[data]").first.wait_for(timeout=10000)
                rows = list_frame.locator("li[data]").evaluate_all("""els=>els.map(e=>{
                    try{const u=new URL(e.getAttribute('data'),location.href);
                        return {workId:u.searchParams.get('workId'), href:u.href,
                                title:(e.innerText||'').replace(/\\s+/g,' ').slice(0,60)}}
                    catch{return null}}).filter(Boolean)""")
                hit = next((r for r in rows if keyword in r["title"]), None)
                if not hit:
                    emit(warning="没找到作业", titles=[r["title"] for r in rows])
                    return
                detail = context.new_page()
                detail.goto(hit["href"], wait_until="domcontentloaded", timeout=15000)
                detail.wait_for_timeout(3000)
                emit(opened=hit["title"], frames=len(detail.frames))
                for f in detail.frames:
                    try:
                        info = f.evaluate("""()=>{
                            const first = document.querySelector('.questionLi, .mark_item');
                            return {
                                hasQuestion: !!first,
                                html: first ? first.outerHTML.slice(0, 1500) : '',
                                inputs: document.querySelectorAll('input').length,
                                radios: document.querySelectorAll('input[type=radio]').length,
                                labels: document.querySelectorAll('.stem_answer, .answer_p, .answerList, label').length
                            };
                        }""")
                    except Exception:
                        continue
                    if info.get("hasQuestion"):
                        emit(frame=urlsplit(f.url).path, **info)
            finally:
                page.close()
        finally:
            home.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "")
    except Exception as exc:
        emit(warning=str(exc))
        sys.exit(1)
