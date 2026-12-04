# SPF LifeTwin

一个跑在自己电脑上的**私人数字生命系统**：本体只读、能力靠加装、每一步都能看见、每次改动都能回退。
有持续身份、长期记忆，能替你干活，也能在你纠正它时慢慢学会你的偏好。

> An agent framework that runs on your own machine. The core is read-only; capabilities are added as
> plugins (workflows). Every risky action goes through a risk gate, every added capability keeps a
> version history, and every run shows what it is doing.

---

## English

**What it is.** A Java 21 agent runtime with a local web workbench (Vue 3) that actually does things on
your machine: files, shell, web, images, Git, plus read-only views of your own data sources. It is
single-user and local-first — one H2 file, no cloud service of its own.

**Why it is different.** Safety is code, not prompt text:

- `selfdev/SelfGuard.java` — the agent can only write `workflows/` and `extensions/`. It cannot edit the
  engine, so "broke it and now it won't start" is structurally impossible.
- `agent/Gate.java` — three risk tiers with **unbypassable hard floors** (force-push, deleting a root,
  skipping verification). Approving does not override those.
- `ToolMastery.java` — trust is scoped to an exact (tool, arguments) pair. Change an argument and it asks
  again; refuse once and the trust is zeroed.
- `WorkflowTools.java` — every added capability is backed up before overwrite and can be rolled back.
- Capabilities are **plugins**: drop a `workflows/*.json` in and it is runnable. No recompile.

**Quick start** (Windows; JDK 21+, Maven, Node.js):

```powershell
npm --prefix workbench ci; npm --prefix workbench run build
$env:DEEPSEEK_API_KEY = 'sk-...'
.\lifetwin.ps1 workbench .      # compiles the backend on first run
```

Self-check: `.\tools\Check-Product.ps1` → backend tests, frontend build, doc formatting, live UI walkthrough.

**Scope, honestly.** Verified on Windows only. UI is Chinese. The model provider receives the context of
each question you ask (see "什么会离开这台电脑" in `使用说明.md`). Contributions welcome — read
[`CONTRIBUTING.md`](CONTRIBUTING.md) first; the security constraints above are not negotiable.

---

## 它和别的 agent 框架有什么不同

大多数 agent 框架把「安全」写进提示词。这个项目把安全**写成代码里的硬约束**：

| 约束 | 实现位置 | 意义 |
|---|---|---|
| 本体只读，只许加装 | `selfdev/SelfGuard.java` | 智能体只能写 `workflows/` 和 `extensions/`，改不了自己的引擎，「改坏了不能用」从源头不可能 |
| 风险分三档 + 不可绕过的硬红线 | `agent/Gate.java` | 只读直接跑、写操作问你、强推/删根/跳过校验一律拒绝，批了也不放行 |
| 掌握度只在同类放大信任 | `ToolMastery.java` | 同一个「工具 + 精确参数」被批准 N 次后不再追问；换个参数就要重新问；被拒一次清零 |
| 加装可回退 | `WorkflowTools.java` | 每次覆盖前自动备份，一键退回上一版，回退本身也能再退回来 |
| 凭据写库前隐去 | `Memory.redact()` | 读到含口令的文件不会中断对话，值会被替换成 `[已隐去]` |

它不是「提示词堆出来的 agent」：工具的权限、角色的白名单、工作流的执行顺序都是 Java 里的硬约束。

## 快速开始

需要 **JDK 21+**、**Maven**、**Node.js**。Windows 上：

```powershell
git clone https://github.com/Xia0xiaoshuan/-a-little-sour-agent.git lifecore
cd lifecore

# 1. 前端（后端依赖在第一次启动时自动构建，不用手动跑 mvn）
npm --prefix workbench ci
npm --prefix workbench run build

# 2. 配好模型密钥（任选一种）
$env:DEEPSEEK_API_KEY = 'sk-...'   # 或者用工作台的模型对话框填一次

# 3. 打开工作台（首次会自己编译后端，约一两分钟，之后秒开）
.\lifetwin.ps1 workbench .
```

想先手动编译也行：

```powershell
mvn -B install -DskipTests dependency:build-classpath "-Dmdep.outputFile=target/classpath.txt"
```

浏览器会自动打开。第一次进来，对话页会列出**「开始之前还差 N 件事」**——选模型、有一个能复用的工作流、
把学习通数据同步进来，每一项都写着具体怎么做。

## 确认它没坏

一条命令：

```powershell
.\tools\Check-Product.ps1
```

依次跑后端测试、前端构建、文档格式、真机界面回归，最后给 `ALL PASS (4 steps, ~60s)`。
只想跑测试：`mvn -o -B test`（当前基线 **493 项全绿**，Failures 0 / Errors 0）。

## 核心概念

**角色（Role）**：它此刻是什么身份、能动哪些工具、最多几步。
**智能体（Agent）**：一块编制——用哪个角色、绑哪些工作流、是否只读。新建的一律先是**草稿**，发布后才派活。
**工作流（Workflow）**：`workflows/*.json`，一串定好的工具调用。丢一个文件进来就能用，不需要改代码。
**计划（Plan）**：遇到多步任务，它会先列拆解、再逐步推进，全程显示在界面上。

三者的关系：智能体 = 角色 + 工作流集合 + 只读开关。你在「配置」页改，不用读代码。

## 加一个能力（不写代码）

跟它说：

> 把「先列出工作区文件，再读其中最新的文本文件的前 20 行」做成一个叫 latest-lines 的工作流

它会调用 `workflow_create` 生成并校验：工具名必须真实存在、参数必须对得上、角色必须存在，
写完之后还会**回读一遍**；任何一步不过就拒绝写入并说清原因，目录里不留半成品。
覆盖同名工作流时旧版本自动备份，配置页能一键回退。

想手写也可以，格式见 [`workflows/README.md`](workflows/README.md)。

## 目录结构

```
src/main/java/life/spf/
  agent/          AgentLoop 主循环、Gate 风险门、ToolSpec/ToolRegistry、Mastery
  model/          DeepSeek 客户端与请求/响应形状
  tools/          文件、命令、网络、视觉、代码、GitHub 等工具
  selfdev/        SelfGuard（本体只读）、SelfDev（改→编译→测试→分支提交）、SelfTools
  LifeAgent.java  装配：角色 → 工具集 → 风险门 → 上下文 → 循环
  Workbench.java  本地 HTTP 工作台（NDJSON 流式事件）
  WorkflowTools.java  工作流加载、执行、生成、版本回退
workbench/        Vue 3 + Vite 前端
lifecore-spring-boot-starter/  可选的 Spring Boot 适配（核心零框架依赖）
workflows/        可插拔工作流（丢一个 JSON 进来就能用）
tools/            构建、自检、扫描、报告等脚本
docs/             设计、验收清单、开发记录
```

## 现在能用 / 现在不能用

**能用**（都有真机验证）：多轮对话与工具调用、审批卡片与硬红线、角色与智能体草稿、
按需求生成工作流、工作流版本回退、定时任务与结果推送、掌握度、团队并行、
学习通与 QQ 的只读视图、本机一键自检。

**不能用或没验证**：

- **读图**：管道通了，但当前配置的模型不接受图片输入，服务端会明确回「不支持」。换一个视觉模型即可。
- **学习通截止时间**：平台不公布这个字段（列表页和详情页都没有），工具会如实说明而不是编造。
- **QQ 只读视图**：需要先 `.\lifetwin.ps1 qq listen` 收一轮消息，否则本地库是空的。
- **本体升级**：智能体不能改本体，这是设计。要改本体请人工改（或让外部 agent 改）。

**平台**：开发和验证都在 Windows 上（启动器是 PowerShell、凭据用 DPAPI、界面回归用本机 Edge）。
其他平台的代码路径存在但未验证，欢迎实测后反馈。

## 贡献

见 [`CONTRIBUTING.md`](CONTRIBUTING.md)。最重要的两条：

1. **不要放宽安全约束**。硬红线、本体只读、掌握度的精确匹配，放宽任何一条都会被拒。
2. **新增能力就做加装**。能写成工作流的不写 Java；确实要写 Java 的，也要有测试。

## 文档

| 文档 | 内容 |
|---|---|
| [`使用说明.md`](使用说明.md) | 面向使用者的完整手册（每个页面、每个配置项、遇到问题怎么办） |
| [docs/架构模块设计.md](docs/架构模块设计.md) | 本体与插件的边界、三条缝、依赖规则、搬运顺序 |
| [docs/源码解读.md](docs/源码解读.md) | 读源码的入口：主循环、上下文、文件与沙箱、风险门、工作流、多智能体，附核心代码与开发思路 |
| [`docs/LifeCore框架设计.md`](docs/LifeCore框架设计.md) | 架构与关键取舍，包括为什么这么设计 |
| [`docs/验收清单.md`](docs/验收清单.md) | 一步步自助核对，每条都写了「怎么自己验」 |
| [`docs/框架接入与验收.md`](docs/框架接入与验收.md) | 在别的 Java 项目里复用，以及 Spring Boot 接入 |
| [`workflows/README.md`](workflows/README.md) | 工作流格式与生成方式 |

## 许可

[MIT](LICENSE)。
