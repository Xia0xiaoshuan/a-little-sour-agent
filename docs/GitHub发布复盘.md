# GitHub 发布复盘（2026-12-04）

## 结论

仓库已发布：https://github.com/Xia0xiaoshuan/-a-little-sour-agent ，分支 `main`，首次提交 `13df9e9`。
个人访问令牌（PAT）已从对话中移除，改为用 Windows DPAPI（当前用户）加密保存，后续由助理代跑 GitHub 操作。

## 这次踩的坑

1. **远程仓库先被删了，后才想发。** `git push` 直接报 `Repository not found`。
   教训：发版前先 `git ls-remote origin` 确认远程状态，别等推才知道仓库没了。
2. **curl 在这个 shell 里参数解析不稳。** 引号被吞（`printf` 生成的 JSON 丢了 `"`），
   `-H` 后面的 header 被当成 URL，导致 `Problems parsing JSON` 和 `no URL specified`。
   教训：涉及 JSON body + 鉴权的请求，直接写 Python 脚本落盘再执行，不要塞进 `run_command` 一行里。
3. **加密 token 不必须是我这边做。** 项目本来就有 DPAPI 约定（`ModelProfiles.dpapi`、
   `lifetwin.ps1` 读 `%LOCALAPPDATA%/SPF-LifeTwin/deepseek.dpapi`），
   所以 GitHub token 沿用了同一套模式（`github.dpapi`），不新造轮子。
4. **GitHub 仓库 `size_kb=0` 是索引延迟**，不代表推送失败；以 `git log` / `git status` 为准。

## 凭据存储约定

- 密文位置：`%LOCALAPPDATA%\SPF-LifeTwin\github.dpapi`（DPAPI `CurrentUser` 作用域）
- 辅助脚本：`%LOCALAPPDATA%\SPF-LifeTwin\secret.ps1`（`-Mode protect|unprotect`）
- 明文只在内存/临时文件里出现，用完立即删除；任何日志、Git 提交里不得出现明文。
- 解密只在该 Windows 用户账户下有效；换机器/换账户需要重新生成 token。

## 代跑 GitHub 操作流程

1. 读取密文 → DPAPI 解密得到 token（仅内存/临时文件，读完即删）。
2. 调 GitHub API（建仓 / 设置简介 / 查仓库状态）或 `git push`（SSH 已有凭据）。
3. 操作完立即销毁内存中的 token；输出里不回显 token。

## 关键结构：发布源是 .publish/，不是工作区本体

- 工作区 `C:\LifeTwin` 是开发现场，含 `.publish-*.py`、`.tmp_api.py`、`tools/gh/` 等本地临时产物，**不发布**。
- `.publish/` 是脱敏后的发布副本（本机盘符、用户名已替换），它自己的 `.git` 才指向 GitHub。
- 所以「推送」永远在 `.publish/` 里做，`git status` 看的也是它。

## 三件可复用件

| 件 | 作用 |
|---|---|
| `.lifetwin/gh_util.py` | 子命令 `whoami` / `repo` / `create` / `pushes` / `setup-remote` |
| `workflows/github-publish.json` | 工作流版自检（4 步只读），`workflow_run github-publish` 一条命令 |
| `publish.ps1` | 入口脚本，默认只自检；`-Push` 才推送到 origin/main |

日常命令：

```powershell
powershell -File C:/LifeTwin/publish.ps1           # 只自检
powershell -File C:/LifeTwin/publish.ps1 -Push     # 自检 + 推送
```

`publish.ps1` 输出故意只用 ASCII：Windows PowerShell 5.1 读无 BOM 的 UTF-8 中文会乱码甚至语法报错。

## 待办

- [x] ~~撤销旧 token~~ —— 用户 2026-12-04 决定保留，继续使用（知情风险）。
