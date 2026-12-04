"""探针：读 viewAttach 的实现，并拦截点击后产生的网络请求，找出真实下载地址。

只读；不会提交任何作业。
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
                    emit(warning="没找到作业")
                    return
                detail = context.new_page()
                requested = []
                detail.on("request", lambda r: requested.append(r.url))
                detail.goto(hit["href"], wait_until="domcontentloaded", timeout=15000)
                detail.wait_for_timeout(3000)

                attach_frame = None
                for f in detail.frames:
                    if "insertCloud" in f.url or "attachment" in f.url:
                        attach_frame = f
                        break
                if attach_frame is None:
                    emit(warning="没有附件 frame")
                    return
                try:
                    source = attach_frame.evaluate("()=> (typeof viewAttach==='function') ? viewAttach.toString() : 'undefined'")
                    emit(viewAttach=source[:1200])
                except Exception as exc:
                    emit(warning="读不到 viewAttach: " + str(exc))

                requested.clear()
                # 点一下附件，然后看页面里是否新出现了带地址的 iframe（预览弹层就是这么干的）
                try:
                    attach_frame.locator(".attach").first.click()
                except Exception as exc:
                    emit(click_error=str(exc)[:100])
                detail.wait_for_timeout(4000)
                for f in detail.frames:
                    if "insertCloud" not in f.url:
                        emit(frame_after_click=f.url)
                try:
                    with detail.expect_download(timeout=6000) as download_info:
                        attach_frame.locator(".attach").first.click()
                    download = download_info.value
                    target = detail.context.browser if False else None
                    path = os.environ.get("LIFETWIN_DELIVERABLES") or str(
                        pathlib.Path(__file__).resolve().parents[2] / "作业交付")
                    path = os.path.join(path, "模板")
                    os.makedirs(path, exist_ok=True)
                    download.save_as(os.path.join(path, download.suggested_filename))
                    emit(downloaded=download.suggested_filename)
                except Exception as exc:
                    emit(download_note="没有触发下载：" + str(exc)[:100])
                interesting = [u for u in requested
                               if any(k in u.lower() for k in ("status", "download", "attach", "preview",
                                                              "pdf", "doc", "file", "object"))]
                emit(requested=interesting[:15])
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
