"""Read the logged-in student's course pages. Emit NDJSON; keep session URLs in the browser."""
import json
import os
import pathlib
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = pathlib.Path(os.environ["LOCALAPPDATA"]) / "SPF-LifeTwin/coursework-browser"
READER = pathlib.Path(__file__).with_name("reader.js").read_text(encoding="utf-8-sig").replace("export function", "function")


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


def read_attachments(detail):
    """抓作业页上的附件与模板线索。

    学习通的附件不一定用 <a> 渲染，所以同时看三样：可能的链接、附件容器的文本、题干里的图片。
    一个都找不到就返回空列表——不编造。
    """
    found = []
    for frame in detail.frames:
        try:
            batch = frame.evaluate("""()=>{
                const out=[];
                document.querySelectorAll('a[href]').forEach(a=>{
                    const href=a.getAttribute('href')||'';
                    if(!href||href.startsWith('javascript'))return;
                    const text=(a.innerText||'').trim().slice(0,80);
                    const blob=(href+' '+text).toLowerCase();
                    if(/\\.(docx?|pdf|xlsx?|pptx?|zip|rar|7z|txt|csv)(\\?|$)/.test(blob)
                       || /attach|ananas|download|附件|模板/.test(blob))
                        out.push({kind:'link', text:text, href:href});
                });
                document.querySelectorAll('[class*=attach],[class*=fj],[class*=file],[class*=accessory]')
                    .forEach(el=>{
                        const text=(el.innerText||'').trim().slice(0,120);
                        if(text) out.push({kind:'text', text:text});
                    });
                document.querySelectorAll('[class*=mark_item] img').forEach(img=>{
                    const src=img.getAttribute('src')||'';
                    if(src) out.push({kind:'image', href:src});
                });
                return out;
            }""")
        except Exception:
            continue
        for item in batch:
            if item not in found:
                found.append(item)
    return found[:20]


def open_assignment_list(page):
    """点开作业页并拿到列表 iframe，失败重试。

    实测同一账号两次全量扫描会漏掉不同课程：作业入口有时点得太早，
    iframe 还没加载出来就放弃了。这里退回去重试两次，比静默少一门课要好。
    """
    last = None
    for attempt in range(3):
        try:
            page.goto(page.url, wait_until="domcontentloaded")
            page.wait_for_timeout(800 + attempt * 1200)
            page.get_by_text("作业", exact=True).first.click(timeout=9000 + attempt * 3000)
            frame = frame_for(page, "/work/list")
            frame.locator("body").wait_for(timeout=15000)
            return frame
        except Exception as exc:
            last = exc
            emit(warning="作业入口第 " + str(attempt + 1) + " 次未就绪，重试")
    raise ValueError("页面未加载或登录已失效：%s" % (last,))


def inspect_course(context, name, href):
    page = context.new_page()
    detail = None
    try:
        page.goto(href, wait_until="domcontentloaded")
        frame = open_assignment_list(page)
        seen = set()
        while True:
            batch = frame.evaluate("()=>{" + READER + ";return readAssignments()}")
            if not batch and not any(s in frame.locator("body").inner_text() for s in ("暂无", "没有作业", "0/0")):
                raise ValueError("无法识别列表")
            links = frame.locator("li[data]").evaluate_all("""els=>Object.fromEntries(els.map(e=>{
                try{const u=new URL(e.getAttribute('data'),location.href);return [u.searchParams.get('workId'),u.href]}
                catch{return ['', '']}
            }))""")
            fresh = [a for a in batch if (a["courseId"],a["workId"]) not in seen]
            if batch and not fresh:
                raise ValueError("分页未前进")
            for item in fresh:
                seen.add((item["courseId"],item["workId"]))
                item["course"] = name
                href = links.get(item["workId"], "")
                if not item["done"] and campus(href) and urlsplit(href).path.endswith("/work/task"):
                    detail = detail or context.new_page()
                    try:
                        detail.goto(href, wait_until="domcontentloaded",timeout=12000)
                        if campus(detail.url):
                            questions = detail.locator(".questionLi .mark_name")
                            parts = questions.all_inner_texts()
                            if not parts:
                                parts = detail.locator(".mark_item").all_inner_texts()
                            if questions.locator("img").count():
                                parts.append("含图片，需补充图示。")
                            item["instructions"] = "\n".join(parts).strip()[:2200]
                            extra = read_attachments(detail)
                            if extra:
                                item["attachments"] = extra
                                names = [e.get("text", "").split("\n")[0] for e in extra
                                         if e.get("kind") == "text" and e.get("text")]
                                if names:
                                    item["instructions"] = (item["instructions"]
                                        + "\n\n【附件】" + "、".join(names))[:2400]
                    except Exception:
                        emit(warning=name + "：部分题目详情未读到")
                emit(assignment=item)
            nxt = frame.get_by_text("下一页",exact=True)
            if not nxt.count() or not nxt.first.is_visible() or nxt.first.evaluate(
                "e=>!!e.closest('[disabled],.disabled,[aria-disabled=true]') || e.className.includes('disable')"):
                break
            nxt.first.click(timeout=4000)
            page.wait_for_timeout(500)
        emit(course=name)
    finally:
        if detail:
            detail.close()
        page.close()


def scan(pw, selected):
    # Attach only to the dedicated LifeTwin profile, or start it headlessly.
    try:
        port = int((PROFILE/"DevToolsActivePort").read_text().splitlines()[0])
        browser = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port),timeout=2000)
        context = browser.contexts[0]
        owned = False
    except Exception:
        context = pw.chromium.launch_persistent_context(str(PROFILE),channel="msedge",headless=True)
        owned = True
    home = context.new_page()
    try:
        home.goto("https://i.chaoxing.com/",wait_until="domcontentloaded")
        if "passport" in (urlsplit(home.url).hostname or ""):
            raise ValueError("学习通登录已失效，请重新登录专用浏览器")
        home.get_by_text("课程",exact=True).first.click(timeout=10000)
        frame = frame_for(home,"/visit/interaction")
        frame.locator("li.course h3 a").first.wait_for(timeout=10000)
        cards = frame.locator("li.course[courseid] h3 a").evaluate_all("els=>els.map(e=>[e.innerText.trim(),e.href])")
        chosen = [(name,url) for name,url in cards
          if campus(url) and (selected in ("全部", "all", "*") or name==selected)]
        if not chosen:
            raise ValueError("当前课程列表找不到指定课程")
        for name,url in chosen:
            try:
                inspect_course(context,name,url)
            except Exception as exc:
                emit(warning=name+"："+(str(exc) if isinstance(exc,ValueError) else "页面未能读取"))
    finally:
        home.close()
        if owned:
            context.close()


def login(pw):
    """Open the dedicated profile for an interactive login and persist the session on close."""
    try:
        port = int((PROFILE/"DevToolsActivePort").read_text().splitlines()[0])
        context = pw.chromium.connect_over_cdp("http://127.0.0.1:" + str(port),timeout=2000).contexts[0]
    except Exception:
        context = pw.chromium.launch_persistent_context(str(PROFILE),channel="msedge",headless=False)
        owned = True
    else:
        owned = False
    page = context.new_page()
    try:
        page.goto("https://i.chaoxing.com/",wait_until="domcontentloaded")
        page.bring_to_front()
        page.get_by_text("课程",exact=True).first.wait_for(timeout=300000)
        print("学习通登录会话已就绪",flush=True)
    finally:
        page.close()
        if owned:
            context.close()


if __name__ == "__main__":
    try:
        with sync_playwright() as pw:
            if sys.argv[1:] == ["--login"]:
                login(pw)
            else:
                scan(pw,sys.argv[1])
    except Exception as exc:
        emit(warning=str(exc) if isinstance(exc,ValueError) else "浏览器启动或读取失败，请检查专用登录会话")
        sys.exit(1)
