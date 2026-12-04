# Windows 桌面 MCP

此服务将桌面工具暴露给支持 MCP 2026-07-28 的本机客户端。服务通过 STDIO 运行；每个请求独立携带协议版本。文件、Office 窗口和审计记录属于业务状态。客户端断开输入管道后，Java 服务退出。

## 构建与入口

在仓库根目录用 JDK 21+、Maven、Python 3 构建。完整发布测试还需要 npm；原生软件测试需要可用的桌面 Office。

~~~powershell
.\tools\Test-Release.ps1 -Jdk 'C:/Program Files/Java/jdk-24' -Office
.\lifetwin.ps1 desktop list
.\lifetwin.ps1 desktop call officeWindows '{}'
.\lifetwin.ps1 desktop call writeNote '{"name":"会议提纲","text":"先复核项目证据"}'
.\lifetwin.ps1 desktop do-cloud '请用 Word 创建名为“周报草稿”的文档，内容是“本周已完成项目复核”。'
~~~

desktop call 直接在本机调用。do-cloud 把本条任务和工具 schema 交给 DeepSeek 选择一个工具；执行结果只返回本地客户端。直接指定文本的命令建议在 PowerShell 7 中使用。当前支持创建新文件、列出文件、读文本、日历草稿、原生 Word/Excel/PowerPoint 创建与重新打开、Office 窗口枚举及最小化/还原/聚焦。Windows 自身的前台激活策略可能拒绝聚焦。窗口命令以当前 Windows 会话中的进程 ID 和受支持的 Office 安装路径校验目标。

LifeTwin 默认输出到 .lifetwin/desktop-files，环境变量 LIFETWIN_DESKTOP_ROOT 可指定独立目录。文件同名时保留已有文件，修改窗口需要指定进程和动作。服务在 .desktop-audit.tsv 追加 UTC 时间、调用 ID、工具和结果，省略正文和窗口标题。Office 临时文件和最终文件使用同一目录所在卷的硬链接发布，已在 NTFS 测试。

## 其他 MCP 客户端

将 command 设为本机 java.exe 的绝对路径，args 设为 -jar 和 desktop-mcp/target/desktop-mcp-0.1.0-SNAPSHOT.jar 的绝对路径，env 设置 LIFETWIN_DESKTOP_ROOT。直接使用 server/discover 或 tools/list；SDK 会处理每个请求的版本元数据。该模式要求支持 2026-07-28 的客户端。服务不监听网络端口。

## 版本与依据

2026-11-28 核对 Maven Central 的正式版：Spring Boot 4.2.0、Spring AI 2.1.0、MCP Java SDK 2.2.0、Spring AI Alibaba Graph 2.1.0.0。核心应用同步迁移 Jackson 3。Spring AI 对 2026-07-28 的配置名是 MODERN。协议和 SDK 版本号各自独立。[Spring AI Modern Server](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-modern-server-boot-starter-docs.html) · [MCP 协议版本](https://modelcontextprotocol.io/specification/versioning)

## 验收

protocol_test.py 使用独立进程和真实 JSON-RPC 管道，覆盖无握手调用、新进程读取产物、拒绝不支持的版本、路径和文件名约束、禁止覆盖、日历时间、审计、EOF 退出。--office 增加真实 Office 文件生成与重开及进程范围检查。另在本机以官方 Java 客户端调用新建的测试 Word 窗口，核对 Windows IsIconic 确认最小化和还原；真实 DeepSeek 选取 writeNote 并成功创建验收笔记。

## 读取已有 Office 文件

将文档放在 LIFETWIN_DESKTOP_ROOT 指定的工作目录，使用文件名、格式和章节号读取：

~~~powershell
.\lifetwin.ps1 desktop call readOfficeDocument '{"name":"周报","format":"xlsx","section":1}'
~~~

Word 的第 1 节是正文段落和表格；Excel 按工作表编号返回单元格地址及格式化的值；PowerPoint 按幻灯片编号提取顶层文本框。章节从 1 开始。返回值包含 sectionName、sectionCount、text、truncated 和 nextOffset。长内容用相同参数附加上一段的 nextOffset 续读；分页期间请保持文件内容一致。每次读取最多 12000 个 UTF-16 单元，保留 Unicode 字符边界。图片、OCR、图表和版式不在文本预览范围内。

读取在本机完成，支持 8 MiB 以内的 Office 文件，解包上限 32 MiB 和 2048 个条目。公式使用工作簿已有的缓存值，不启动 Office 重新计算。实际可读取的文件名规则与其他桌面工具相同。
