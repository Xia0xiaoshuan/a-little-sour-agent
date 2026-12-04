"""驱动 LifeTwin 工作台做真实使用测试：走 /api/chat 的 NDJSON 流，按策略回答审批卡片。

用法：python drive.py <port> <role> <question> [--approve tool1,tool2] [--deny-rest]
输出：每一类事件的摘要 + 最终回答。
"""
import http.client
import json
import sys

HOST = "127.0.0.1"


def request(port, method, path, body=None, headers=None):
    conn = http.client.HTTPConnection(HOST, port, timeout=900)
    base = {"Origin": f"http://{HOST}:{port}"}
    if body is not None:
        base["Content-Type"] = "application/json"
    if headers:
        base.update(headers)
    payload = json.dumps(body) if body is not None else None
    conn.request(method, path, payload, base)
    return conn, conn.getresponse()


def main():
    port = int(sys.argv[1])
    role = sys.argv[2]
    question = sys.argv[3]
    approve = set()
    if "--approve" in sys.argv:
        approve = {t.strip() for t in sys.argv[sys.argv.index("--approve") + 1].split(",") if t.strip()}
    if "--approve-all" in sys.argv:
        approve = None  # None 表示全部批准

    session = "@workbench"
    if "--new-chat" in sys.argv:
        conn, resp = request(port, "POST", "/api/chats", {})
        session = json.loads(resp.read().decode("utf-8"))["session"]
        conn.close()
        print(f"--- 新对话 {session}")

    conn, resp = request(port, "POST", "/api/chat",
                         {"model": "deepseek-v4-flash", "message": question,
                          "session": session, "role": role},
                         {"Accept": "application/x-ndjson"})
    print(f"--- HTTP {resp.status} role={role} session={session}")
    started = True
    steps = 0
    try:
        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if not line:
                continue
            try:
                event = json.loads(line)
            except json.JSONDecodeError:
                print("!! 非法事件行:", line[:200])
                continue
            if "step" in event:
                steps = event["step"]
                print(f"[步骤 {event['step']}/{event['steps']}]")
            elif "tool" in event:
                tool = event["tool"]
                result = (tool.get("result") or "").replace("\n", " ")
                print(f"   ↳ {tool['name']} ({tool['risk']}): {result[:220]}")
            elif "approval" in event:
                card = event["approval"]
                allow = approve is None or card["tool"] in approve
                print(f"   ? 审批 {card['tool']}: {card['reason']}")
                print(f"     参数 {card['arguments'][:220]}")
                print(f"     -> {'批准' if allow else '拒绝'}")
                request(port, "POST", f"/api/approvals/{card['id']}", {"approve": allow})
            elif "approvalDone" in event:
                pass
            elif "team" in event:
                print(f"   ◈ 团队派发：{event['team']['total']} 个成员 {event['team']['members']}")
            elif "teamDone" in event:
                done = event["teamDone"]
                print(f"   ◈ 成员完成 {done['finished']}/{done['total']}："
                      f"{done['name']} {'成功' if done['ok'] else '失败'}")
            elif "result" in event:
                print("\n===== 最终回答 =====")
                print(event["result"]["answer"])
            elif "error" in event:
                print("!! 错误:", event["error"])
    finally:
        conn.close()
    print(f"\n--- 共 {steps} 步")


if __name__ == "__main__":
    main()
