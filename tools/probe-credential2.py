"""二分定位：服务端到底拦哪一段。"""
import json
import sys
import urllib.error
import urllib.request

PORT = int(sys.argv[1])
BASE = f"http://127.0.0.1:{PORT}"

CASES = [
    ("a", 'token="<OOV>")'),
    ("b", 'token="<OOV>"'),
    ("c", 'token="x"'),
    ("d", 'token="ab"'),
    ("e", 'token=abcd'),
    ("f", 'oov_token="<OOV>"'),
    ("g", 'oov_token=\\"<OOV>\\"'),
    ("h", 'Tokenizer(num_words=1000, oov_token="<OOV>")'),
    ("i", 'padding="post"'),
    ("j", 'verbose=1'),
]


def save(tag, instructions):
    body = json.dumps({"assignment": {
        "courseId": "probe2", "workId": tag, "course": "探测", "title": "probe-" + tag,
        "due": "", "instructions": instructions, "done": False}, "version": 0},
        ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request(BASE + "/api/coursework/save", data=body, method="POST",
                                     headers={"Content-Type": "application/json; charset=utf-8",
                                              "Origin": BASE})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            response.read()
            return "OK"
    except urllib.error.HTTPError as error:
        return f"HTTP {error.code} " + error.read().decode("utf-8")[:60]


for tag, text in CASES:
    print(f"{tag} {text!r:52s} -> {save(tag, text)}")
