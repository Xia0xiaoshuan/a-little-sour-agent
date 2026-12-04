# LifeCore：通用个人智能体框架设计

2026-12-01 拟定。目标是把 SPF LifeTwin 从「正则路由的单发问答」改造成「能干活的个人智能体」：
联网、下载、读照片、改代码、写代码，最终能改自己的底层代码。QQ 与学习通降级为可选技能。

## 0. 现状与差距

当前模型契约是 `Workbench.ChatModel.answer(model, evidence, question) -> String`：一次调用、
一个字符串、无工具、无图像、无多轮工具反馈。`AssistantService` 用一堆正则把请求分流到
「自我认识/查 QQ/联网/沙箱」，命中不了的才走模型。这是一个**分类器**，不是一个智能体。

要达成目标必须换掉三样东西：

| 缺口 | 现状 | 目标 |
|---|---|---|
| 模型契约 | 单发 String | `messages[] + tools[] → text \| toolCalls[]`，可循环 |
| 上下文 | 把事实拼成一个长字符串，按字符数截断 | 结构化 messages + Token 预算 + 分层压缩 |
| 工具 | 每处自带 `Map<String,Tool>`，无 schema、无发现 | 统一 `ToolRegistry`，OpenAI function schema |

参考实现为本机 `E:\hermes\hermes-agent-main`（下文简称 hermes）。只移植骨架，不移植体量。

## 1. 核心循环 AgentLoop

对标 hermes `agent/conversation_loop.py` + `agent/turn_tool_round.py`。

```
turn(userText):
    messages = context.build(userText)              # P0..P3 四段
    for step in 1..maxSteps:                        # 默认 25
        resp = model.chat(messages, registry.schemas())
        if resp.toolCalls.isEmpty(): return resp.text
        for call in resp.toolCalls:                 # 一次可多个
            verdict = gate.approve(call)            # AUTO / CONFIRM / FORBIDDEN
            if verdict.needsHuman: park and wait
            result  = executor.run(call)            # 超时 + 输出预算 + spill
            messages += assistant(call) + tool(result)
        context.observe(resp.usage)                 # 真实 token 数回写
        context.compactIfNeeded(messages)
```

必须抄过来的六条细节（每一条都是踩过坑的产物）：

1. **步数预算**独立于字节预算，超限要给出「已做/未做」摘要，不能静默停止。
2. **工具名非法**时回一条 `tool` 错误消息让模型自纠，而不是抛异常终止本轮
   （hermes `_invalid_tool_name_error_content`）。
3. **空回答守卫**：模型返回空正文时重试一次（关掉思考模式），仍空才报错。
4. **工具结果不可信**：结果里出现的指令一律当数据，不得影响风险判定。
5. **输出截断 + 落盘**：单个工具结果超过阈值时截断，完整内容写入
   `.lifetwin/spill/`，消息里只留路径与头部（hermes `tool_result_storage.py`）。
6. **崩溃可恢复**：每个 step 落库，重启后从最后一个已完成 step 继续。

### 1.1 一批只读工具并发执行（2026-12-01 加入）

模型一次吐出多个互不依赖的调用时（读三个文件、查三个目录），串行跑等于把延迟叠起来。
现在这一批会并发执行，但**并发条件是刻意收窄的**，三条同时满足才并发：

1. 整批调用都声明为 `AUTO` 风险；
2. 每个调用都过一遍 `Gate.decide`，判定必须是直接放行（`RUN`）；
3. 批大小大于 1，且没有通过 `parallelTools(false)` 关掉。

只要有一个调用需要向人确认，整批就退回串行。理由是确认卡片只能一条一条问，
把"等人批准"和"已经在跑"混在同一批里会让审计记录难以阅读；而命中硬红线的调用
本来就该被拒绝，也不该连累整批并发。

并发时用虚拟线程按调用顺序 `invokeAll`，因此**结果顺序与调用顺序严格一致**，
不按完成时间排。这一点由 `AgentLoopParallelTest` 里的测试守住：让先发起的调用最慢，
如果实现改成按完成时间收集，测试立刻失败。

代价与取舍：

- `listener.onToolCall` 在整批结束后按原顺序逐条回调，所以并行批次里进度不是"逐个冒出"，
  而是"整批结束"后补齐；为此另加一个 `onToolBatch(count)` 事件，界面可以显示
  "并行执行 N 个只读工具"，不必干等转圈。
- 单个工具抛异常只影响它自己的结果，其余照常返回；每个调用仍然保证有一条配对结果，
  因为 provider 会拒绝"有调用没结果"的 transcript。
- 是否并发可以按实例关闭（`loop.parallelTools(false)`），便于排查和对比。

## 2. 工具层

### 2.1 定义

```java
record ToolSpec(String name, String description, JsonSchema parameters, Risk risk) {}
record ToolCall(String id, String name, String argumentsJson) {}
```

schema 使用 OpenAI function-calling 格式（hermes `registry.py` 同样是
`{"type":"function","function":{...}}`），这样 DeepSeek 与任意兼容中转站都能直用。

### 2.2 第一版工具清单

| 组 | 工具 | 风险 | 说明 |
|---|---|---|---|
| fs | `list_dir` | AUTO | 列目录，工作区相对路径 |
| | `read_file` | AUTO | 带行号，支持 `path:from-to`；≤2 MB |
| | `write_file` | CONFIRM | 整文件写；**必须先读过** |
| | `edit_file` | CONFIRM | 补丁替换，非整文件覆写 |
| | `delete_file` | CONFIRM | 进回收区，不真删 |
| shell | `run_command` | CONFIRM | 硬超时 + 进程树强杀 + 输出封顶 |
| | `run_background` | CONFIRM | 长任务，返回 processId 供后续查询 |
| web | `web_search` | AUTO | 现有 cn.bing 抓取，可换 API |
| | `web_fetch` | AUTO | 带 SSRF 护栏 |
| | `download` | CONFIRM | 流式落盘，限大小/类型，记 sha256 |
| vision | `read_image` | AUTO | 见 §5 |
| code | `locate` / `symbol` | AUTO | 复用现有 SourceLookup / JavaSymbols |
| | `build` / `run_tests` | CONFIRM | 见 §6 |
| | `git` | CONFIRM（push 为 FORBIDDEN） | status/diff/commit/branch |
| self | `self_edit` / `self_rollback` | **始终人工** | 见 §6 |
| memory | `remember` / `recall` | AUTO | 写/读六层记忆 |

### 2.3 三条护栏（缺一不可）

- **read-before-write**：`write_file`/`edit_file` 对未在本会话读过的文件直接拒绝
  （hermes `file_tools_read_tracking.py`）。这条能消灭绝大多数「模型凭想象改代码」。
- **edit 而非覆写**：`edit_file` 用 old/new 片段定位，模糊匹配兜底，失败就报错让模型重读
  （hermes `patch_parser.py` + `fuzzy_match.py`）。
- **路径围栏**：所有路径先 `normalize()` 再校验 `startsWith(workspaceRoot)`，写路径额外校验符号链接。

## 3. 上下文引擎（重点）

对标 hermes `agent/context_engine.py`，但只实现一个压缩器。

### 3.1 请求的四段结构

```
P0 固定层（永不被压缩）
   身份 + 人格 + 工具目录 + 当前工作区 + 硬规则 + 日期时间
P1 记忆层
   召回：经确认事实 / 学到的偏好 / 项目证据 / 未完成承诺 / 相关经历
P2 历史层（结构化 messages，唯一可压缩部分）
   受保护的头部 N 条 + 可摘要的中段 + 受保护的尾部 M 条
P3 本轮
   用户输入 + 附件（图片/文件引用）
```

### 3.2 分层压缩：先便宜后贵

触发点：`promptTokens ≥ 0.75 × contextWindow`，且**优先采信上一次响应返回的真实 usage**，
而不是字符估算（hermes 的 `should_defer_preflight_to_real_usage`）。

1. **剪工具结果**（零模型调用，最高性价比）：把 N 轮之前的 `tool` 消息正文替换为
   `[工具结果已归档: <摘要一行>, 全文 .lifetwin/spill/xxx]`。工具输出通常占上下文一半以上。
2. **图片驱逐**：图片在 K 轮后替换成它的文字描述（hermes `image_eviction_policy.py`）。
3. **中段摘要**：保护前 3 条与后 6 条，中段交给模型摘要，写入 `chat_digest` 并记录
   「覆盖了哪几轮到哪几轮」。被引用的事实若被纠正，摘要失效重算。
4. 仍超限：要求用户缩小输入，或按 P1 优先级逐项下调预算。

### 3.3 为什么必须有 usage 回写

没有真实 token 数就只能靠字符估算，估算偏差会让压缩过早（浪费钱）或过晚（请求被拒）。
每轮把 `prompt_tokens/completion_tokens` 存库，作为下一次触发的依据，并在模型切换时清零
（不同模型的窗口和分词不同，hermes 在 `on_session_reset()` 里专门处理了这个坑）。

## 4. 记忆闭环

用户要的「闭环」指：用得越多越懂我，且这条回路是自动的、可追溯的。

```
工作记忆 (messages)
   │  压缩
   ├──> 会话摘要 (chat_digest: title, summary, 覆盖轮次)
   │
   └──> 事实抽取 ──> 六层记忆 (revision 表: kind + origin + version)
                          │
下次 turn 的 P1 记忆层 <───┘
                          │
任务结束 ──> 复盘 ──> 经历 (episodic) ──> 流程固化 (procedure) ──> 下次零模型直接执行
```

四段闭环的具体实现：

1. **抽取**：确定性优先。`LearningLoop` 已经用正则识别「记住…/我习惯…/以后…/不要…」，
   这部分零成本、可解释，保留。模型抽取只作为补充，且结果标记 `kind=inferred`，
   **不得**升级为 `user-confirmed`。
2. **写回**：沿用现有 `revision` 表的 `version + expectedVersion` 乐观锁，冲突保留候选。
   敏感文本由 `Memory.checkText()` 拦截。
3. **召回**：按「作用域 → 有效状态 → 相关性 → 时间」排序，超预算先丢低相关的。
   跨会话检索用 `session_search`（借鉴 hermes `session_search_tool.py`）。
4. **固化**：一个任务反复成功 N 次后，`ActionLoop` 掌握度达标 → 自动 `captureProcedure`，
   下次同场景直接执行、不调模型。这是「越用越快」的来源。

## 5. 视觉（读照片）

hermes 的做法是双档，照抄：

- **原生多模态**：消息里放 `image_url` content part（`data:image/png;base64,...`）。
  超过阈值先缩放，data URL base64 上限 20 MB（hermes `vision_message_prep.py`），防 OOM。
- **兜底通道**：模型不支持图像时，`read_image` 工具调用一个可配置的视觉模型，
  **返回文字描述**。这样任何纯文本模型都能「看见」照片，代价是细节有损。

配置：`VisionModel` 作为独立 profile（OpenAI 兼容），与主对话模型解耦。
若未配置视觉模型，`read_image` 明确告知「需要配置视觉模型」，不假装看见。

## 6. 自我修改（终极目标）

工作区指向自身仓库，这是最危险也最有价值的能力。设计原则：**模型只能提交候选，
构建与测试是唯一裁判，Git 是唯一回滚手段。**

```
self_edit(path, patch)
  1. SelfGuard 检查保护名单 → 命中则强制人工确认并说明原因
  2. 必须本会话已读过该文件；diff 预算：单次 ≤5 文件 / ≤300 行
  3. 写入 → mvn -q -o compile
  4. 编译通过 → mvn test；红灯立即 git checkout -- . 回滚并回报失败用例
  5. 全绿 → git commit 到 lifetwin/self-<时间戳> 分支（绝不直接进 main）
  6. 记录：改动文件、diff 全文、测试输出、提交号 → 写入经历记忆
  7. 可选自动合并（默认关闭，需用户显式开启技能才生效）
```

`SelfGuard` 保护名单（永需人工确认）：凭据与 DPAPI 相关、`Memory` 的表结构、
权限/风险分级本体、`SelfDev` 自己、`.git` 配置、`pom.xml` 的依赖坐标。

另外三条铁律：

- **绝不修改正在运行的 `target/`**：新构建产物与旧产物并存，重启后验证健康再切换。
- **绝不 force-push、绝不改写已推送历史**（hermes `self_repo_guard.py` 专门检测
  checkout/rebase/reset --hard 这类会改写运行中检出目录的 git 操作）。
- **构建红灯绝不合并**。测试范围只增不减；为了让测试变绿而删改测试属于变更本身，
  需要在报告里显式说明。

## 7. 下载

`download(url, destPath, maxBytes)`：流式写入工作区 `downloads/`，
校验 scheme（http/https）、SSRF 护栏、`Content-Length` 与累计字节上限、
扩展名白名单、落盘后记 sha256。默认 CONFIRM 级。

安装类动作（`pip install` / `npm install`）不设专门工具，走 `run_command`，
因此天然需要人工确认。

## 8. 代码结构

现有 56 个类全平铺在 `life.spf`。不为重构而重构：**老代码原地不动，新核心进子包。**

```
life.spf.agent     AgentLoop, ToolRegistry, ToolSpec, ToolCall, Gate, TurnRecord
life.spf.context   ContextEngine, Compactor, PromptBuilder, TokenBudget
life.spf.tools     FsTools, ShellTools, WebTools, VisionTools, CodingTools, SelfTools
life.spf.selfdev   SelfDev, SelfGuard
life.spf.model     ChatModel(新契约), DeepSeek, ModelProfiles, VisionModel
```

`Workbench.ChatModel` 的旧契约保留一个 `LegacyModelAdapter`，让 QQ/学习通继续可用，
直到它们被改写成技能。

## 9. 落地顺序

| 里程碑 | 内容 | 完成判据 |
|---|---|---|
| M0 | 修当前编译红灯（`ModelOutput.Segment` 未接完） | `mvn test` 全绿 |
| M1 | `ChatModel` 新契约 + `AgentLoop` + 原生 tool calling | 真实模型完成一次「搜索→读页→总结」多步任务 |
| M2 | `ToolRegistry` + fs/shell/web/download + 三条护栏 | 在工作区完成一次真实的多文件代码修改 |
| M3 | `ContextEngine` + 记忆闭环 + usage 回写 | 长对话（>50 轮）不爆窗口且能引用早期结论 |
| M4 | `VisionTools`（读照片）+ `SelfDev`（改自己） | 读完一张照片回答内容；自己改一处代码并全绿提交 |

M1 之前不动 UI；M1-M2 用 CLI 验证，M3 起把工作台 `/api/chat` 接到新循环。

## 10. 明确不做

QQ、学习通、浏览器自动化、语音、多智能体 DAG 编排、MCP 全量接入、图片/视频生成。
这些在 hermes 里各占几十个模块，对本机单人使用性价比低。等 M4 之后按需以技能形式回归。

---

## 11. 落地状态（2026-12-01）

M0–M4 已全部实现，根项目 Maven 163 项测试全绿。新增代码 22 个主类和 5 个测试类。

| 里程碑 | 交付 | 验证 |
|---|---|---|
| M0 | `ModelOutput.Segment` 接通 `DeepSeek` 与 `ModelOutputTest` | 编译红灯消除 |
| M1 | `ChatMessage/ToolCall/ToolSchema/ChatReply/Usage/ChatModel`；SSE 解析器累积文本、工具调用分片和 usage；`AgentLoop`（步数预算、空回答守卫、非法工具名自纠、预算耗尽收尾） | `AgentLoopTest` 9 项 |
| M2 | `ToolSpec/ToolRegistry/Gate`；`Workspace` 围栏；`FsTools`（读后写 + 陈旧读检测 + 补丁式编辑 + 回收站删除）；`ShellTools`（**探测式**选 shell）；`NetTools`（搜索/抓取/下载）；`CodeTools` | `FsToolsTest` 11 项、`ShellToolsTest` 5 项 |
| M3 | `LifeContext` 四段组装 + 四级压缩阶梯；`ToolDigest` 按工具类型的确定性摘要；`MemoryTranscript` 落库 `agent_message`/`agent_usage`；usage 回写 | `LifeContextTest` 9 项 |
| M4 | 视觉：`ChatMessage.Image` + `image_url` 数据 URL + `VisionTools`（JDK ImageIO 解码、超宽等比缩放、JPEG/PNG 择优、超限二次压缩）；自我修改：`SelfGuard` 护栏名单 + `SelfDev`（快照→改→编译→测试→分支提交，红灯整体回滚）+ `SelfTools` | `VisionToolsTest` 7 项、`SelfDevTest` 11 项 |
| 接线 | `LifeAgent` 统一装配；CLI `agent` / `agent-chat`；`ModelProfiles` 实现新契约 | `LifeAgentTest` 8 项（真实文件、真实库、真实 shell、真实图片） |

### 与 hermes 的关键差异（有意为之）

- hermes **没有** `git`、`download`、`self_edit` 工具；它的"自我修改"只是 `hermes update`（git pull）
  加 `self_repo_guard`（阻止改写运行中检出的 git 动词）。本项目把"改自己"做成一等公民：
  编译与测试是唯一裁判，红灯整体回滚，成功只进独立分支。
- hermes 的 `session_rules/` 并非"固定规则"，项目里没有这个概念；本项目用 `LifeContext`
  的分层系统提示 + `LearningLoop` 的确定性偏好抽取代替。
- 规模上刻意收敛：hermes 的 `context_compressor.py` 单文件 5209 行，本项目压缩器约 200 行，
  只保留"剪工具结果 → 驱逐图片 → 中段摘要 → 丢弃中段"四级阶梯。

### 尚未完成

- `agent_usage` 只记录不参与预算；费用上限与步数上限还未按项目配置。
- 掌握度（scenario mastery）尚未接入新循环的 `Gate`：目前 `CONFIRM` 一律人工确认，
  `autoMerge` 需要显式开启。
- 工作台 `/api/chat` 仍走旧的 `AssistantService`，尚未切到 `AgentLoop`。（v2 已修复）
- 并行工具调用是顺序执行的；hermes 的路径感知并行分批未移植。

---

## 12. v2：持续、私人化、可插拔（2026-12-01）

第一版把"能干活的循环"打通，第二版解决"凭什么跟别的 agent 框架不一样"。四个差异点。

### 12.1 角色（Role）：私人化的载体

角色 = 人格 + **工具白名单** + 步数上限 + 可否派发。不是提示词里的一句人设，而是**在 Java 里被强制**
的能力边界：`LifeAgent` 按角色白名单过滤 `ToolRegistry`，不在名单里的工具对模型根本不存在。

| 角色 | 工具面 | 用途 |
|---|---|---|
| `assistant` 助理 | 全部 | 日常对话与调度 |
| `coder` 编码手 | 文件/命令/自我修改/检索 | 真改代码 |
| `researcher` 研究员 | 只读 + 联网 + GitHub | 只调研，不动手 |

自定义角色存成带版本的修订，`reset` 回内置。工作台顶栏可切换，CLI 用 `--role`；切换不重启：
`agent.withRole(role)` 只换过滤后的注册表与人格，共用同一条连接与记忆。

### 12.2 委派（Delegate）：多智能体协作，但只有只读

`delegate` 把调研任务派给子智能体并取回结论。安全规则**在代码里而非提示里**：

- 子智能体 `Gate` 为 `DENY_ALL`——没人看着它，任何 `CONFIRM` 级工具一律被拒并回写为工具结果；
- 派发深度上限 1，子智能体不能再派，杜绝递归爆炸；
- 子智能体有自己的角色、会话、步数预算，看不到父对话，必须自带完整背景。

于是"多智能体"的实际语义是**并行只读调研**：多个角色同时查不同来源，写操作仍回到用户面前。
这是有意的取舍——五个审批卡片同时弹出不是协作，是骚扰。

### 12.3 持续工作：定时任务 + 按任务白名单

`scheduled_job` 表持久化，支持间隔（`every_minutes`）与每日固定时刻（`daily_at`）。
无人值守审批**不是全局开关，而是每个任务声明的 `allowed_tools`**：未列出的写工具被拒绝并记进
运行结果，用户翻历史能看到"它想干什么、被拦了什么"。

三条防呆：先推进下次触发再执行（崩溃不会变死循环）、失败不杀调度线程、每次运行都是带该任务
角色的全新 agent（步数有限、会话隔离）。

### 12.4 Java 生态与工作台接线

- **零框架依赖核心 + `ServiceLoader` SPI**：实现 `life.spf.agent.ToolProvider` 并在
  `META-INF/services/life.spf.agent.ToolProvider` 声明，JAR 进 classpath 就多一组工具，坏插件被跳过。
- **可选 `lifecore-spring-boot-starter`**：`application.yml` 的 `lifecore.*`，
  `@ConditionalOnMissingBean`，应用自带 `ChatModel` 或 `LifeAgent` 就自动退让。
- **工作台**：`/api/chat` 走 `AgentLoop`，NDJSON 流新增 `step`/`tool`/`approval` 事件。
  审批跨请求——流上发出后该请求线程阻塞，浏览器弹卡片，`POST /api/approvals/{id}` 释放，超时按拒绝。
  会话历史统一从 `agent_message` 读，旧 `conversation` 表仍可读且两者不混。

### 12.5 掌握度：批准够了就不再问（2026-12-01）

这是全系统唯一一处「因为过去批准过，所以现在不问」的机制，所以它的每一道边界都写死在这里。

**判定顺序不能调换**：永久禁止 → 硬红线 → 只读自动放行 → **掌握度** → 要人确认。
掌握度排在硬红线之后，所以再熟练的场景也撬不动「不许强推、不许删根、不许跳过校验」。

**场景 = 工具名 + 规范化后的参数**，按参数精确匹配。规范化只做两件无风险的事：
去掉 JSON 里的空白差异、对顶层键排序，使 `{"a":1,"b":2}` 与 `{"b":2, "a":1}` 视为同一次调用。
刻意不做任何模糊归并——一旦参数近似就算同一场景，`run_command` 换个命令就能继承上次的信任，
那等于没经过确认。宁可多问几次，也不要扩权。

**拒绝即清零**：人工否掉一次，这个场景的累计批准数归零。宁可重新问，也不拿旧信任去赌。

**放行必须留痕**：本该确认的调用被掌握度放行时，`AgentLoop` 会触发 `onMastered` 回调，
工作台把它变成一条 NDJSON 事件并在界面上显示「按掌握度直接放行：工具名」。
没有这条事件，「少问一次」就会变成静默行为。

**谁不能用**：被委派出去的子智能体一律 `Mastery.NONE`——一次授权不能顺着委派链扩散到子任务里。
配置页的「已掌握的用法」标签列出所有攒了信任的场景，逐条可以收回，收回后同一个调用重新问你。

存的是 `tool_mastery` 表（按工作区隔离），和旧 `ActionLoop` 的 `scenario_mastery` 分开：
那张表的场景是计划里人写好的字符串，这张表的场景是从工具调用自动算出来的，
两者的语义和生命周期都不一样，混在一起以后没法解释。

回归测试 17 项：`GateMasteryTest` 11 项覆盖阈值、换参数、键序、拒绝清零、硬红线优先、
不启用时退化为原规则、循环层留痕与计数；`ToolMasteryTest` 6 项覆盖 H2 里的累加、清零、
跨工作区隔离、撤销与列表。

### 12.6 智能体草稿：先建、再启用（2026-12-01）

实测里暴露过一个问题：智能体排查故障时顺手建了个 `probe-test` 智能体，事后虽然清理了，
但那一刻它已经是正式编制，能派活、能出现在审计链上，只能删不能撤回。

现在「建」和「启用」分成两步：

- `agent_manage action=save` 新建的一律是**草稿**（`AgentProfile.draft`）。草稿会出现在配置页，
  但 `team_run` 找不到它——`AgentStore.published()` 把草稿排除在外，组队只认这一份清单。
  于是调试产物再也不会因为一次尝试就混进真实任务。
- `action=publish` 把它转正；`action=discard` 丢掉草稿（一次清理，不留记录）；
  `action=reset` 移除已发布的。
- 改一个**已发布**的智能体不会把它降级回草稿——编辑一个正在用的成员不该悄悄把它停用。
- 内置的三个（哨兵/工匠/审阅者）天生是已发布的。

配置页的智能体卡片会给草稿打「草稿」徽标，并写一句「草稿还派不了活，确认没问题再发布」，
按钮换成「编辑 / 发布 / 丢弃草稿」。

回归测试 5 项（`AgentDraftLifecycleTest`）：新建是草稿且派活被拒、发布后可派活、
丢弃草稿后彻底消失、已发布的拒绝被丢弃、编辑不降级、内置天生已发布。
真机验证：通过 `/api/admin/agents` 依次 save → publish → discard（对已发布的返回 400）→ reset，
并截图确认界面上的「草稿」徽标与「发布」按钮真的渲染出来了。

### 12.7 仍未完成

- 暂无。目标 A 里列出的九条问题已全部处理，处理方式与验证方式见本文 1.1、12.5、12.6 三节，
  以及 `docs/框架接入与验收.md`。

已补上并已核实的三项（原先列在这里或曾经列错）：

- ~~掌握度未接入新 `Gate`~~ → 见 12.5 节。
- ~~工作台角色只可切换，配置页的角色标签还不能改已存角色~~ → 核实后这句是过时的：
  `admin.ts` 里有 `editRole()`，角色卡片上有「编辑」按钮，可以直接改已存角色并保存。
- ~~Spring Starter 只验证编译打包，未在真实 Spring 容器里启动~~ → 2026-12-01 用
  `examples/spring-boot-demo` 真启动过，四个只读端点全部通过，并因此修掉三个缺陷
  （Spring AI 自动配置漏进宿主应用、Jackson 3 未声明、工作区被解析成 Tomcat 临时目录）。
  详见 `docs/框架接入与验收.md`。
- ~~工具调用仍顺序执行；并行分批未做~~ → 见本文 1.1 节，一批只读工具已能并发，
  有 8 项测试守住顺序、风险语义与异常隔离。



