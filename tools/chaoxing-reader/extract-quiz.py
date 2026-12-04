"""抽取客观题：题干 + 题型 + 全部选项，输出 JSON。

只读，不点击任何选项、不提交。
用法：python extract-quiz.py <课程名> <作业标题关键字> <输出json>
"""
import json
import os
import pathlib
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"

READ = """()=>{
    const out=[];
    document.querySelectorAll('.questionLi').forEach(q=>{
        const stemEl = q.querySelector('.mark_name');
        if(!stemEl) return;
        const typeEl = stemEl.querySelector('.colorShallow');
        const stem = stemEl.innerText.replace(typeEl ? typeEl.innerText : '', '').trim();
        const options = [];
        q.querySelectorAll('.stem_answer .answerBg').forEach(o=>{
            const letter = (o.querySelector('.num_option')?.innerText || '').trim();
            const body = (o.querySelector('.answer_p')?.innerText || '').trim();
            if(letter || body) options.push(letter + ' ' + body);
        });
        out.push({
            id: q.getAttribute('data') || '',
            type: typeEl ? typeEl.innerText.trim() : '',
            stem: stem,
            options: options
        });
    });
    return out;
}"""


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


def main(course_name, keyword, output):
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
                emit(warning="找不到课程")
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
                detail.goto(hit["href"], wait_until="domcontentloaded", timeout=20000)
                detail.wait_for_timeout(3500)
                questions = []
                for f in detail.frames:
                    try:
                        batch = f.evaluate(READ)
                    except Exception:
                        continue
                    if batch and len(batch) > len(questions):
                        questions = batch
                pathlib.Path(output).write_text(
                    json.dumps({"course": name, "assignment": hit["title"], "questions": questions},
                               ensure_ascii=False, indent=1), encoding="utf-8")
                emit(saved=output, count=len(questions),
                     sample=questions[0] if questions else None)
            finally:
                page.close()
        finally:
            home.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main(sys.argv[1], sys.argv[2], sys.argv[3])
    except Exception as exc:
        emit(warning=str(exc))
        sys.exit(1)
