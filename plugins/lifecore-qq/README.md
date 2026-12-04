# lifecore-qq — QQ 渠道插件

QQ 从内核里搬出来之后住在这里：协议适配、收件研判、自动回复、固定汇报、命令与路由。
内核只知道「有个 id 叫 `qq` 的插件注册了工具、可能接住 `qq ...` 命令、可能接住 `/api/ext/qq/...` 路由」。

## 内核给它什么（`ExtensionContext`）

| 拿到 | 用途 |
|---|---|
| `scope()` / `project()` / `dataDirectory()` | 项目作用域、当前项目、自己的数据目录 |
| `facts()` | 读写和智能体同一份记忆（含 `origin`：自己写下的任务不能反过来印证自己） |
| `inbox()` | 内核的收件端口：幂等投递、状态流转归内核，插件只负责「怎么收到」 |
| `personaVoice()` / `transcript(session, 预算)` | 起草回复时要的人设措辞和**本会话自己的**历史 |
| `registry()` | 注册工具（照样过风险门、照样能被角色白名单挡掉） |
| `ext.Credentials` | 凭据闸门；发消息、存模板都要过它，规则只有内核一份 |

拿不到的东西同样是设计的一部分：没有风险门、没有本体文件写权限、没有绕过审批的路径。

## 这里有什么

| 类 | 干什么 |
|---|---|
| `OneBotSender` / `OneBotEvents` / `OneBotHttpReceiver` / `OneBotWebSocket` | OneBot v11 的收发与解析 |
| `MessageInbox` | QQ 自己的表（草稿、措辞样例、聊天历史）；通用收件已交给内核端口 |
| `MessageTriage` / `GroupMessageRouter` / `MessageWorkflow` | 一条消息值不值得看、该不该建待办 |
| `ConsequenceClassifier` / `ReplyAuthorization` / `DraftQueue` / `AutoReplyGate` / `AutoReplyWorkflow` / `ReplyContext` | 后果 × 授权 × 掌握度，决定「自动回」还是「留草稿」 |
| `StandingReport` / `StandingReportRunner` | 用户写好的固定汇报模板 |
| `QQTools` / `ReplyTools` / `QQCommand` / `QQExtension` | 工具、命令、HTTP 路由的入口 |

## 构建

```powershell
# 内核 jar 先进本地仓库（插件以 provided 依赖它）
mvn -q install -DskipTests
mvn -f plugins/lifecore-qq/pom.xml test
```

集成测试（`QQExtensionIT`，`mvn verify` 阶段）会把打好的 jar 放进临时项目的 `extensions/lib`，
验证「装上去 → 工具出现 → 卸下去 → 工具消失」。

## 现在还没接上（第 4 步）

`QQExtension` 目前只注册 `qq_recent` 这一个只读工具。命令（`qq listen` / `qq reply` / `qq report` /
`qq confirm`）与 `/api/qq/*` 路由分别由 `QQCommand`、待搬的 Workbench 段落实现，
第 4 步把它们接到 `Extension.command(...)` 与 `Extension.route(...)` 上。
