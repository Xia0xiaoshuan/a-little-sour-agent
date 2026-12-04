# 渠道抽离设计：把 QQ 移出内核

这份文档把「把 QQ 从内核里移出去」拆到可执行粒度。**先说结论：搬得动，但内核还差两个端口。**
差什么、怎么补、搬完长什么样，下面逐条写清。

## 一、QQ 到底占了内核多少

**19 个专属类、1620 行**，加上 `Workbench` 里 3 处路由与 29 处引用、`LifeTwin` 里一条命令分发、
`SourceTools` 里一个只读工具。逐个点名：

| 类别 | 文件 | 行数 | 搬走后内核还要它吗 |
|---|---|---|---|
| 协议适配 | `OneBotSender` `OneBotEvents` `OneBotHttpReceiver` `OneBotWebSocket` | 313 | 不要 |
| 收件与研判 | `MessageInbox` `MessageTriage` `GroupMessageRouter` | 345 | 不要 |
| 自动回复 | `AutoReplyGate` `AutoReplyWorkflow` `ReplyAuthorization` `ReplyContext` `ConsequenceClassifier` `DraftQueue` | 462 | 不要 |
| 固定汇报 | `StandingReport` `StandingReportRunner` | 139 | 不要 |
| 入口与工具 | `QQCommand` `QQTools` `ReplyTools` | 286 | 不要 |
| 编排 | `MessageWorkflow` | 75 | 不要 |

搬走之后，内核里不该再出现 `qq`、`OneBot`、`inbox`、`triage` 这些词。

## 二、内核还缺的两个端口（这是真阻碍）

插件现在能拿到 `Facts`（记忆）、`ToolRegistry`（工具）、日志、目录。QQ 还额外需要两样：

### 1. 收件端口（Inbox）—— 缺

`qq listen` 的核心是「收到一条消息 → 存下来 → 研判 → 决定要不要建任务」。现在这件事做在
`MessageInbox` 里，它直接开数据库、直接建表，插件够不着。需要内核提供一个**与渠道无关**的收件端口：

```java
public interface Inbox {
    /** 存一条来件；同一外部 id 重复投递只存一次（幂等），返回是否为新建。 */
    boolean accept(Inbound message) throws Exception;
    /** 待处理 / 已处理 / 已忽略 的流转。 */
    void mark(String externalId, Status status) throws Exception;
    List<Inbound> pending(int limit) throws Exception;
    record Inbound(String channel, String externalId, String sender, String body,
                   Instant received, Kind kind, boolean doNotDisturb, Mention mention) {}
    enum Kind { PRIVATE, GROUP }
    enum Mention { NONE, ALL, DIRECT }
    enum Status { PENDING, HANDLED, IGNORED }
}
```

**为什么归内核**：这张表和「待办」「事实」是同一类东西——**跨渠道的任务状态**。
今天只有 QQ，明天可能有邮件、日历；把幂等与去重做在每个插件里，等于每个渠道各错一遍。
插件负责「怎么收到」，内核负责「收到之后算不算一条、存哪里」。

### 2. 路由与命令端口 —— 声明了，没接上

`Extension.route(...)` 和 `Extension.command(...)` 已经在接口里，但**没有任何代码调用它们**。
要补两处：

- `Workbench`：核心路由没命中时，把请求交给插件（`/api/ext/<id>/...`，并保留原标题路径的别名，
  这样前端一行都不用改）
- `LifeTwin`：内置命令不认识时，依次问插件 `command(args)`

## 三、搬完之后的样子

```
src/main/java/life/spf/
  ext/Inbox.java              ← 新增：渠道无关的收件端口（内核）
  CoreInbox.java              ← 新增：实现（本体内部，直接管 inbound_message 表）
  Workbench.java              ← 少 3 处路由、少 QQ 字段，多一段「兜底交给插件」
  LifeTwin.java               ← 少一条 qq 命令，多一段「问插件接不接」
  SourceTools.java            ← 只留非渠道的只读视图；qq_recent 走插件

plugins/lifecore-qq/
  pom.xml                     依赖本体
  src/main/java/life/spf/plugins/qq/
    QqExtension.java          实现 Extension：start 注册工具、command 接 "qq listen"、route 接 /api/qq/*
    OneBot*.java              （从内核原样搬来，只改 package 与 import）
    Message*.java  AutoReply*.java  Standing*.java  Reply*.java  QQTools.java
  src/main/resources/META-INF/services/life.spf.ext.Extension
```

**前端零改动**：插件路由保留 `/api/qq/*` 这些原路径，Workbench 做兜底转发。

## 四、六步搬运，每步一个可回退提交

| 步 | 动作 | 验证 |
|---|---|---|
| 1 | 内核加 `Inbox` 端口 + 实现，`MessageInbox` 改为委托它 | 现有收件测试全绿 |
| 2 | `Workbench` 加插件兜底路由 + `LifeTwin` 加插件命令分发 | 用一个假插件验证「接住了」 |
| 3 | 建 `plugins/lifecore-qq` 模块，把 19 个类 `git mv` 过去、改 package | 插件模块独立编译通过 |
| 4 | `QqExtension` 串起来：工具/命令/路由 | 手动验证：收一条消息、回一条消息 |
| 5 | 内核删空壳（`SourceTools` 的 qq 部分、Workbench 的 QQ 字段） | `grep -ri 'qq\|onebot\|inbox' src/main/java/life/spf` 只剩端口与兜底 |
| 6 | `tools/Build-Plugins.ps1` 构建插件 jar 进 `extensions/lib`，挂到 `Check-Product.ps1` | 一键自检四步全绿 |

**回退点**：每步一个提交，出问题退回上一步，不牵连其它模块。

## 五、这套设计的取舍（说清楚，免得以后返工）

1. **收件端口归内核，协议归插件。** 有人会问「为什么不干脆全给插件」。因为幂等、去重、状态流转
   是**跨渠道的正确性问题**，各写一遍必然各错一遍；而「怎么连 NapCat」是适配问题，天生该在插件里。
2. **不给插件开风险门。** 插件可以发消息（那是它的业务），但发消息要不要你点头由内核的 `Gate` 决定。
   插件越不了这条线，`ExtensionContext` 里根本没有 Gate。
3. **不做「插件热插拔不重启」。** 类加载器换 jar 会在 Windows 上锁文件，换来的是用户删不掉插件。
   现在的做法是「放进去、重启、生效」，诚实且可预期。

## 六、现在的状态

**第 1、2、3 步已完成**（各一个提交）：

- 内核**已有**：`Extension` / `ExtensionContext` / `Facts` / `ToolRegistry` / `Extensions` 装载器、
  `Inbox` 收件端口 + `CoreInbox` 实现（`inbound_message` 这张表归内核）、
  `Workbench` 的 `/api/ext/<id>/...` 兜底路由、`LifeTwin` 的插件命令分发。
- 插件**已有**：`plugins/lifecore-qq` 模块，19 个 QQ 类与其测试已 `git mv` 进 `life.spf.plugins.qq`，
  模块可独立编译（`mvn -f plugins/lifecore-qq/pom.xml test`）。
- 内核**暂时编译不过**：`AssistantService`、`Workbench`、`WorkbenchAgent`、`Workflow`、`LifeTwin`
  里还留着调用已搬走类的 QQ 代码。这不是疏忽，是第 4/5 步要删的那几段——本步按计划只搬不接线，
  搬完内核必然少几块砖。第 4 步（`QQExtension` 接命令/路由/工具）与第 5 步（删内核空壳）一起收口。

### 补记：原方案低估了「机械搬运」

这份文档原先说「补完两个端口，剩下就是机械搬运」。实测不成立，19 个类里有 6 处直接抓着
**包内可见**的内核类型——换到插件包之后连编译都过不去（运行时还会 `IllegalAccessError`）：

| 原来抓着什么 | 为什么不能给插件 | 换成什么 |
|---|---|---|
| `Memory.projectScope(路径)` | 路径→作用域映射属于本体 | `ExtensionContext.scope()`，QQ 的几个存储类改为构造时绑定作用域 |
| `Memory.current/append/latest` | 包内可见，40 多个方法 | `Facts`（补了 `origin` 与四参 `remember`） |
| `Memory.checkText`（凭据闸门） | 安全规则抄一份就会各错一遍 | 新增公开的 `life.spf.ext.Credentials`，`Memory` 反过来委托它 |
| `Persona.voice(memory, scope)` | 包内可见 | `ExtensionContext.personaVoice()` |
| `Memory.messages(scope, session)` | 包内可见 | `ExtensionContext.transcript(session, 预算)` |
| `AssistantService.LEARN_ID` | 包内常量，且是 QQ 的学习主题 | 插件自己的 `MessageInbox.LEARN_SUBJECT` |

顺带把两件本就不该在渠道里的事收了回来：`qq listen --workbench` 不再由插件起工作台（界面归本体），
`qq listen` 的智能体工具集也不再借本体的 `Sandbox`/`WebTools`（那是本体的能力，不是渠道的）。

一步一个提交，回退点没变。

### 第 4/5 步也做完了（`e1743fc`、`bb908bc`）

- **插件侧**：`QQExtension` 现在真的接上了三样东西——工具（`qq_recent` + 两个回复工具）、
  命令（`qq listen|reply|report|confirm` → `QQCommand`）、路由（`/api/ext/qq/*` 与老路径 `/api/qq/*` 同时认）。
  QQ 自己的表（草稿、措辞示例、聊天历史）和后台起草线程都搬进了插件；内核的收件表只走 `Inbox` 端口。
- **内核侧**：`Workbench` 的 QQ 字段/线程/`/api/qq/*` 分支、`AssistantService` 的两条 QQ 对话分支、
  `WorkbenchAgent` 的回复工具注册、`Workflow.fromGroupRoute`、`LifeTwin` 的 `qq` 分支全部删除。
  内核重新全绿（382 项测试）。写端点新增一条显式兜底：核心没声明的 POST 先问插件，
  所以前端仍在用的 `/api/qq/*` 不改一行就落到插件里。
- **最后一个窄接口**：`ExtensionContext.compose(modelId, input, instruction)`。渠道要起草回复，
  但模型选择、密钥、超时都在本体；这个端口只产出文本，不执行动作、不碰工具。

### 三处有意为之的行为变化

1. `qq listen --workbench` 不再由插件打开工作台——界面归本体，插件只提供事件入口与路由。
2. 「在对话里说『我想开个长期任务，学习怎么回 QQ 私聊』」这条入口消失了（那是渠道业务逻辑长在助手里）；
   现在每次确认发送后都会自动把正文记成该会话的措辞示例，少一步开关。
3. `qq listen` 的智能体工具集不再借本体的 `Sandbox`/`WebTools`：那些是本体的能力，
   要接应该由本体把工具交给插件，而不是插件自己拼一套。
4. **§五第 2 条现在才真正成立。** 此前 `ActionLoop`（QQ 回复、固定汇报用它）全文不碰内核 `Gate`，
   「插件越不了这条线」只是文档愿望。现在 `ActionLoop` 执行每一步前必须问内核，
   而插件只拿到只读的 `ext.Guard`（只能说「不行」，没有 `confirm`、没有掌握度表、不能自我批准）。
   代价是：QQ 对外发送的**正文**现在也要过内核那 10 条硬红线——一句话里带 `shutdown`、`rm -rf /`
   之类会被拒发并给出中文原因。这是有意为之（和回复文本过 `Credentials` 同一个先例）。
   仍未接：`WorkspaceAgent` 的 `run-command` 路径还是只受 `ActionLoop` 自己的策略约束。


