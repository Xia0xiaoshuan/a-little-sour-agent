# 可插拔工作流 (pluggable workflows)

把一个 `*.json` 工作流规格丢进这个目录,`qq listen` 启动时会自动装载,**无需重建代码**就给智能体加一个可复用能力。

## 带 `nodes` 的文件是「树」,不是工作流

一份规格除了 `steps`(一串工具调用),还可以声明 `nodes`(依赖 + 通过标准 + 需要的工具)。
带 `nodes` 的文件是**工作树**:它可能跨轮次、需要停下来等人、可能被打断,用
`.\lifetwin.ps1 tree start <名字>` 开起来,进度与人读记录落在 `<数据目录>/runs/`。

- 它不会出现在 `workflow_list` 里——`workflow_run` 一次跑不完一棵需要问人的树;
- `tools` 名必须是真注册过的工具,否则那一步在界面上会显示缺工具(树本身照样能建、能记状态);
- 现有的两棵:`homework-loop`(学习通作业)、`qq-reply-loop`(QQ 私信回复),
  结构、不变量与用例见 `docs/学习回路-两条工作树.md`。

```json
{
  "name": "homework-loop",
  "version": 1,
  "description": "……",
  "nodes": [
    { "id": "n1", "goal": "读取待办作业", "deps": [], "capability": ["homework_scan"],
      "accept": "……", "kind": "SEQ" }
  ]
}
```

两种来源,同一种格式:
- **人写模板**:你按下面的结构手写一个 `.json`。
- **智能体自捕获**:某个场景掌握度达标后,智能体把它执行过的计划导出成同样的 `.json`(`WorkflowLibrary.export`)。

装载后,工作流和自动捕获的流程进同一张表,**同样受风险门和掌握度约束**——FORBIDDEN 的工具(发文件/加好友/学习通提交/简历投递)永远不会因为写进文件就被自主执行。

## 规格结构

```json
{
  "name": "工作流名称(唯一)",
  "description": "这个工作流做什么",
  "scenario": "掌握度归属的场景名(可空)",
  "trigger": {
    "source": "qq-group",
    "pattern": "收到请回复",
    "captures": ["who"]
  },
  "steps": [
    { "tool": "工具名", "arguments": "参数，可用 {{占位符}}", "rationale": "这一步为什么" }
  ]
}
```

回放时用 `{{key}}` 占位符按运行参数替换。工具名必须是引擎已注册的工具。

## 自动触发 (trigger，可选)

有了 `trigger`,工作流就能在**场景真的发生时自己跑**,不用你每次手动触发——这就是通用触发引擎。

- `source`:事件来源。`qq-group`(群消息)、`qq-private`(私聊),或 `*`/`any`/留空=任意来源。
- `pattern`:正则。事件文本命中就触发。
- `captures`:正则里的**命名分组**(如 `(?<who>\S+)`),命中后把分组值填进同名 `{{who}}` 占位符。

触发后走的还是回放那条路:**风险门和掌握度照旧**。所以一个会 `reply-group` 的触发工作流,第一次命中只会提议并等你 `qq confirm`;这个场景掌握够了才自动发。FORBIDDEN 工具永远不触发。

没有 `trigger` 字段的工作流只能被显式调用,不会自动触发(向后兼容,老文件照常工作)。

启动时日志会打印 `已武装自动触发: [xxx.json]`,表示哪些工作流带了触发条件。`example-trigger.json` 是一个示例。

---

# 面向使用者的补充（2026-12-01）

上面讲的是**自动触发**那条路（QQ 消息命中正则就跑）。日常用得更多的是另一条：
**显式调用**——让智能体用 `workflow_list` 看、用 `workflow_run` 跑。两份读的是同一个目录、
同一份格式，下面这些是这次补的、你需要知道的部分。

## 谁能跑（`roles`）

```json
{ "roles": ["coder"] }
```

限定只有哪些角色能跑这个工作流。空数组或不写 = 任何角色。角色 id 是 `assistant` / `coder` /
`researcher`，或你自己在配置页建的角色。

## 参数只有一个时可以偷懒

```json
{ "tool": "run_command", "arguments": "mvn -o -B test", "rationale": "跑全套测试" }
```

工具只有一个必填参数时，`arguments` 直接写那个值，引擎会替你包成
`{"command":"mvn -o -B test"}`。两个以上参数就得写完整的 JSON 字符串。

## 让智能体帮你生成（`workflow_create`）

不用手写。跟它说清楚套路，它会生成文件并校验：

> 把「先列出工作区文件，再读其中最新的文本文件的前 20 行」做成一个叫 latest-lines 的工作流

`workflow_create` 的校验是**写入前 + 写入后各一次**：

1. 写之前：名字格式、`description` 非空、`steps` 非空且不超过 20 步、工具必须真实存在、
   归一之后必填参数必须齐全、`rationale` 非空、角色必须存在
2. 写之后：立刻回读，确认能加载、步骤数一致、工具都可用

任何一步不过就**拒绝写入并说明原因**，还会把刚写的文件删掉——不会在目录里留下半成品。
覆盖同名工作流时旧版本自动备份到 `extensions/.versions/workflows/<名字>.<时间戳>.json`。

## 工作流不提升权限

每一步仍然走风险门：只读工具直接跑；会改磁盘或执行命令的仍然问你（除非掌握度已达标）；
命中硬红线的一律拒绝，工作流救不了它。**工作流是「顺序的复用」，不是「权限的提升」。**

## 本体与加装

`workflows/` 和 `extensions/` 是智能体唯一能写的两个目录，其余全是本体、只读。
这条规则的原因见 `src/main/java/life/spf/selfdev/SelfGuard.java` 的注释：
所有安全属性都写在源码里，能改源码的智能体就能给自己放宽权限。

## 版本与回退

每次覆盖同名工作流之前，旧版本会自动备份到
`extensions/.versions/workflows/<名字>.<时间戳>.json`。三个地方都能回退：

| 在哪 | 怎么做 |
|---|---|
| 对话里 | `workflow_versions` 看有哪些版本，`workflow_rollback` 回退（不指定时间戳就是最近一次） |
| 配置页 | 「工作流」标签下每张卡片会列出最近三个版本，点「回退到这一版」 |
| 接口 | `GET /api/admin/workflow-versions`、`POST` 带 `{"action":"rollback","name":…,"stamp":…}` |

回退本身也会先备份当前版本，所以**退错了还能再退回来**。
备份目录在加装区内，符合"只许写加装区"的规则。


