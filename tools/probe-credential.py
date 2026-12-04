"""用最小样例探测运行中的服务端到底拦不拦 SQL 注入示例文本。"""
import json
import sys
import urllib.error
import urllib.request

PORT = int(sys.argv[1])
BASE = f"http://127.0.0.1:{PORT}"


def save(instructions, title):
    body = json.dumps({"assignment": {
        "courseId": "probe", "workId": title, "course": "探测", "title": title,
        "due": "", "instructions": instructions, "done": False}, "version": 0},
        ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request(BASE + "/api/coursework/save", data=body, method="POST",
                                     headers={"Content-Type": "application/json; charset=utf-8",
                                              "Origin": BASE})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return "OK " + response.read().decode("utf-8")[:80]
    except urllib.error.HTTPError as error:
        return f"HTTP {error.code} " + error.read().decode("utf-8")[:120]


CASES = [
    ("sql-short", "SELECT * FROM users WHERE password = '1' OR '1'='1'"),
    ("oov", 'tokenizer = Tokenizer(num_words=1000, oov_token="<OOV>")'),
    ("plain", "这是一段普通说明文字"),
    ("real-secret", "password=hunter2"),
]
for name, text in CASES:
    print(f"{name:12s} -> {save(text, name)}")
