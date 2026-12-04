"""探针：列出某门课程的「资料」区文件，看实验指导书是否在那里。

作业说明里只有「实验X实验报告，以图片形式提交」，题目本身可能挂在课程资料里。
只读，不下载、不提交。
用法：python probe-course-materials.py <课程名>
"""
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
    return None


READ_FILES = """()=>{
    const out = [];
    const push = (name, href, extra) => {
        if (!name) return;
        out.push({name: name.trim().slice(0, 120), href: href || '', extra: extra || ''});
    };
    document.querySelectorAll('a[href]').forEach(a => {
        const text = (a.innerText || '').trim();
        if (!text) return;
        const href = a.getAttribute('href') || '';
        if (/\\.(docx?|pdf|pptx?|xlsx?|zip|rar|txt)$/i.test(text + href) || /资料|实验|指导/.test(text))
            push(text, href, a.className);
    });
    document.querySelectorAll('[class*=file],[class*=attach],[class*=item]').forEach(el => {
        const text = (el.innerText || '').trim();
        if (text && /\\.(docx?|pdf|pptx?|xlsx?|zip|rar|txt)|实验|指导/.test(text))
            push(text.split('\\n')[0], '', el.className);
    });
    return out.slice(0, 60);
}"""


def main(course_name):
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
                emit(warning="找不到课程", courses=[n for n, _ in cards][:20])
                return
            page = context.new_page()
            try:
                page.goto(target[0][1], wait_until="domcontentloaded")
                page.wait_for_timeout(2000)
                # 课程页顶部的标签：资料 / 作业 / 考试 ...
                found = []
                for label in ["资料", "课程资料", "共享资料"]:
                    try:
                        page.get_by_text(label, exact=True).first.click(timeout=5000)
                        page.wait_for_timeout(2500)
                        emit(clicked=label, frames=len(page.frames))
                        break
                    except Exception:
                        continue
                for f in page.frames:
                    try:
                        info = f.evaluate("""()=>Array.from(document.querySelectorAll('a[href],tr')).map(a=>{
                            if(a.tagName==='TR'){return {row:(a.innerText||'').replace(/\\s+/g,' ').trim().slice(0,120)};}
                            return {text:(a.innerText||'').trim().slice(0,90), href:a.getAttribute('href'),
                                    onclick:(a.getAttribute('onclick')||'').slice(0,120)};
                        }).filter(x=>x.text||x.row)""")
                    except Exception:
                        continue
                    if f.url and 'stu-datalist' in f.url:
                        for item in info:
                            emit(**item)
                emit(total=len(found))
                seen = set()
                for row in found:
                    key = row["name"]
                    if key in seen:
                        continue
                    seen.add(key)
                    emit(file=row["name"], href=row["href"][:160], frame=row["frame"])
            finally:
                page.close()
        finally:
            home.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception as exc:
        emit(warning=str(exc))
        sys.exit(1)
