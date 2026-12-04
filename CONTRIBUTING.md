# 参与开发

## 先跑起来

```bash
# 需要 JDK 21+、Maven、Node.js 20+
mvn install -DskipTests
npm --prefix workbench ci
npm --prefix workbench run build
```

改了后端要重启工作台；只改前端可以用 `npm --prefix workbench run dev` 拿热更新（此时仍需一个后端在跑）。

## 提 PR 之前

```bash
mvn -B test                                  # 后端测试，当前 323 项
npm --prefix workbench run build             # 前端必须能构建
```

Windows 上一条命令搞定：`.\tools\Check-Product.ps1`（测试 + 前端构建 + 文档格式 + 真机界面回归）。

## 四条硬规矩

### 1. 不要放宽安全约束

下面这些是**故意写死的**，改宽了 PR 会被拒：

- `Gate` 的硬红线（强推、删根、跳过测试上生产等）：**审批也不能放行**。
- `SelfGuard` 的只读范围：智能体只能写 `workflows/` 和 `extensions/`，其他一律拒绝并给出可执行的中文原因。
- `ToolMastery` 的场景匹配：**精确匹配**工具名 + 规范化后的参数，不做模糊合并。被拒一次清零信任。
- 子智能体永远 `Mastery.NONE`，不会继承父级的信任。

判断顺序也不能动：`FORBIDDEN → 硬红线 → AUTO → 掌握度 → ASK`。

### 2. 新增能力优先做成加装

能写成工作流（`workflows/*.json`）的就不要写 Java。非要写 Java 的话：

- 工具要有 `ToolSpec`，写清参数、风险等级、是否只读。
- 只读工具会被并行调度，所以必须真的无副作用。
- 配套测试。

### 3. 提示词不是安全边界

「请不要删除文件」不算约束。任何安全要求都要落到 Java 判定上，并且有测试证明拦得住。

### 4. 文档别吹

写「已验证」的要有命令或记录；没验证的写「未验证」。用户会照着文档试，吹一次就失去信任。

## 代码风格

- Java 21，Jackson 用 `tools.jackson.*`（Jackson 3），不要引 `com.fasterxml.jackson.databind`。
- 全角标点、中文文案，面向用户的报错要说清「为什么不行 + 该怎么办」。
- PowerShell 脚本**只用 ASCII**（`.ps1` 无 BOM，写中文在 ANSI 代码页下会乱码）。
- 不要用 PowerShell 改源码（`Set-Content -Encoding UTF8` 会加 BOM，把 Java 编译搞崩）。

## 测试约定

- 用一个脚本化的 `ChatModel` 回放 `ChatReply`，不要打真接口。
- `Transcript.inMemory()` + `Gate.ALLOW_ALL` / `Gate.DENY_ALL` 控制风险门。
- 装配入口：`LifeAgent.open(data, project, model, modelId, confirmer, config, role)`。

## 关于仓库里的假凭据

`CredentialCheckTest` 等测试里有意放了形如 `sk-...`、`ghp_...` 的**假凭据**，用来验证脱敏逻辑。
GitHub 的 push protection 可能会拦，这是预期内的：它们不是真密钥，放行即可。

## 提交信息

写清「为什么」，不要只写「修 bug」。涉及安全判定的改动，在提交信息里说明原有约束没有被放宽。
