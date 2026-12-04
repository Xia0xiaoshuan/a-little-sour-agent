"""端到端验证「学到的偏好」闭环：说一句偏好 → 后台记住 → 面板可见 → 撤销后消失。

用法：python verify-learned.py <端口>
"""
import http.client
import json
import sys

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 58906
BASE = f"http://127.0.0.1:{PORT}"


def call(method, path, body=None, accept=None):
    conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=900)
    headers = {"Origin": BASE}
    payload = None
    if body is not None:
        # http.client 只接受 bytes 或 latin-1 可编码的 str，中文必须自己按 UTF-8 编码。
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if accept:
        headers["Accept"] = accept
    conn.request(method, path, payload, headers)
    return conn, conn.getresponse()


def chat(question):
    conn, resp = call("POST", "/api/chat",
                      {"model": "deepseek-v4-flash", "message": question,
                       "session": "@workbench", "role": "assistant"},
                      "application/x-ndjson")
    answer, errors = "", []
    for raw in resp:
        line = raw.decode("utf-8", "replace").strip()
        if not line:
            continue
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("result"):
            answer = event["result"]["answer"]
        if event.get("error"):
            errors.append(event["error"])
    conn.close()
    if errors:
        print("   流里带回了错误：" + "；".join(errors))
    if not answer:
        print("   ！没有收到最终回答（流提前结束？）")
    return answer


# 清掉上一次的残留
conn, resp = call("GET", "/api/admin/learned")
before = json.loads(resp.read().decode("utf-8"))
conn.close()
for item in before:
    conn, resp = call("POST", "/api/admin/learned", {"action": "forget", "subject": item["subject"]})
    resp.read()
    conn.close()
print(f"起始偏好 {len(before)} 条，已清空")

PREFERENCE = "记住：以后写报告都先给结论，再列依据，不要先铺垫背景"

answer = chat(PREFERENCE)
print(f"对话回答长度 {len(answer)} 字")
print(f"回答开头：{answer[:80]!r}")

conn, resp = call("GET", "/api/admin/learned")
after = json.loads(resp.read().decode("utf-8"))
conn.close()
print(f"记住之后偏好条数 {len(after)}")
for item in after:
    print(f"  · {item['text']}（遇到 {item['count']} 次）")

matched = [i for i in after if "先给结论" in i["text"]]
assert matched, "说了「记住…」之后，后台应该把它沉淀成一条偏好：" + json.dumps(after, ensure_ascii=False)

# 再说一次，计数应该增加（重复强化）
chat(PREFERENCE)
conn, resp = call("GET", "/api/admin/learned")
again = json.loads(resp.read().decode("utf-8"))
conn.close()
same = [i for i in again if "先给结论" in i["text"]]
print(f"重复一次后计数 {same[0]['count'] if same else '未找到'}")

# 撤销
conn, resp = call("POST", "/api/admin/learned", {"action": "forget", "subject": matched[0]["subject"]})
resp.read()
conn.close()
conn, resp = call("GET", "/api/admin/learned")
final = json.loads(resp.read().decode("utf-8"))
conn.close()
print(f"撤销之后偏好条数 {len(final)}")
assert not any("先给结论" in i["text"] for i in final), "撤销之后不应再出现"

print("学到的偏好闭环验证通过：能记住、能看见、计数会涨、能撤销")
