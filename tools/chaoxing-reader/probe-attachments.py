"""探针：打开一个作业详情页，列出页面上所有可能的附件/模板线索。

只读，不点击任何提交按钮。用来确定真实选择器，避免凭猜测写抓取逻辑。
用法：python probe-attachments.py <课程名>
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
    raise ValueError("页面未加载或登录已失效")


def main(selected):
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
            target = [(n, u) for n, u in cards if campus(u) and (selected == "全部" or n == selected)]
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
                links = list_frame.locator("li[data]").evaluate_all("""els=>els.map(e=>{
                    try{const u=new URL(e.getAttribute('data'),location.href);
                        return {workId:u.searchParams.get('workId'), href:u.href,
                                title:(e.innerText||'').split('\\n')[0].slice(0,40)}}
                    catch{return null}}).filter(Boolean)""")
                emit(course=name, assignments=[{k: v for k, v in item.items()} for item in links[:6]])

                candidate = next((i for i in links if campus(i["href"])
                                  and urlsplit(i["href"]).path.endswith("/work/task")), None)
                if not candidate:
                    emit(warning="没有可打开的作业详情页")
                    return
                detail = context.new_page()
                detail.goto(candidate["href"], wait_until="domcontentloaded", timeout=15000)
                detail.wait_for_timeout(3000)
                emit(opened=candidate["title"], url=detail.url)

                # 内容常常在 iframe 里，顶层 document 上可能一个链点都没有。
                anchors = []
                for frame in detail.frames:
                    try:
                        batch = frame.evaluate("""()=>Array.from(document.querySelectorAll('a')).map(a=>({
                            text:(a.innerText||'').trim().slice(0,60),
                            href:a.getAttribute('href')||'',
                            cls:(a.className||'').toString().slice(0,60),
                            parent:(a.parentElement?.className||'').toString().slice(0,60)
                        })).filter(a=>a.href && !a.href.startsWith('javascript'))""")
                    except Exception:
                        continue
                    for item in batch:
                        item["frame"] = urlsplit(frame.url).path
                    anchors.extend(batch)
                interesting = [a for a in anchors
                               if any(k in (a["href"] + a["text"] + a["cls"]).lower()
                                      for k in (".doc", ".docx", ".pdf", ".zip", ".xls", ".ppt",
                                                "attach", "ananas", "download", "附件", "模板", "fj"))]
                emit(frames=len(detail.frames), anchor_total=len(anchors), interesting=interesting[:20])

                # 结构线索：常见附件容器，逐 frame 找
                for frame in detail.frames:
                    for selector in ["[class*=attach]", "[class*=fj]", "[class*=file]",
                                     "[class*=accessory]", "[class*=download]", "img"]:
                        try:
                            found = frame.locator(selector)
                            if found.count():
                                emit(sel=selector, frame=urlsplit(frame.url).path, count=found.count(),
                                     sample=found.first.inner_text()[:60].replace("\n", " "))
                        except Exception:
                            pass
            finally:
                page.close()
        finally:
            home.close()
            if owned:
                context.close()


if __name__ == "__main__":
    try:
        main(sys.argv[1] if len(sys.argv) > 1 else "全部")
    except Exception as exc:
        emit(warning=str(exc))
        sys.exit(1)
