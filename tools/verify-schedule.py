"""验证定时任务的完整生命周期：创建 → 立即运行 → 读回结果 → 删除。

推送功能依赖 lastRun 变化，所以这里必须证明 lastRun 和 lastResult 真的会被写回。
"""
import json
import sys
import urllib.request

BASE = "http://127.0.0.1:" + (sys.argv[1] if len(sys.argv) > 1 else "59732")


def call(path, body=None):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    request = urllib.request.Request(BASE + path, data=data, method="POST" if data else "GET",
                                     headers={"Content-Type": "application/json", "Origin": BASE})
    with urllib.request.urlopen(request, timeout=600) as response:
        return json.loads(response.read().decode("utf-8"))


# 清掉之前测试留下的任务
for job in call("/api/admin/schedules"):
    call("/api/admin/schedules", {"action": "remove", "id": job["id"]})
print("起始任务数: " + str(len(call("/api/admin/schedules"))))

created = call("/api/admin/schedules", {
    "action": "add", "name": "巡检验证", "role": "assistant", "everyMinutes": 60, "dailyAt": "",
    "allowedTools": [], "prompt": "列出当前工作区根目录的文件名，用一句话总结。",
})
job = next(item for item in created if item["name"] == "巡检验证")
print(f"创建成功 id={job['id']} enabled={job['enabled']} nextRun={job['nextRun']}")
print(f"初始 lastRun={job['lastRun']!r}")

call("/api/admin/schedules", {"action": "run", "id": job["id"]})
after = next(item for item in call("/api/admin/schedules") if item["id"] == job["id"])
print(f"运行后 lastRun={after['lastRun']!r}")
first = [line for line in after["lastResult"].splitlines() if line.strip()]
print("结果首行: " + (first[0] if first else "(空)"))

assert after["lastRun"], "lastRun 必须被写回，否则界面上的推送永远不触发"
assert after["lastResult"], "lastResult 必须被写回"

paused = next(item for item in call("/api/admin/schedules", {"action": "pause", "id": job["id"]})
              if item["id"] == job["id"])
print(f"暂停后 enabled={paused['enabled']} nextRun={paused['nextRun']!r}")
assert paused["enabled"] is False and not paused["nextRun"]

remaining = call("/api/admin/schedules", {"action": "remove", "id": job["id"]})
print(f"删除后剩余 {len(remaining)} 个任务")
assert all(item["id"] != job["id"] for item in remaining)

print("定时任务生命周期验证通过")
