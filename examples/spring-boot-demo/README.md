# Spring Boot 示例宿主应用

这是一个**只做验证**的最小 Spring Boot 应用：它自己不写任何 `@Bean`，全部依赖
`lifecore-spring-boot-starter` 的自动装配，用来证明 starter 能被真实应用装起来。

四个只读端点：

| 端点 | 返回什么 |
|---|---|
| `/lifecore/ping` | 角色 id 与解析后的工作区 |
| `/lifecore/info` | 角色、工具清单、预算、记忆作用域、定时任务是否可用 |
| `/lifecore/tools` | 24 个工具的名字、风险级别（AUTO / CONFIRM / FORBIDDEN）与说明 |
| `/lifecore/config` | 配置原文、解析后的绝对路径、`lifecore.workspace` 的属性来源 |

`/lifecore/config` 里的 `workspaceOrigins` 是刻意加的：排查"配置被莫名改掉"时，
必须能一眼看到到底哪个属性源提供了这个值。

## 跑起来

~~~powershell
# 全程在仓库根目录执行；第一次要联网下依赖
mvn install -DskipTests
cd lifecore-spring-boot-starter; mvn install -DskipTests; cd ..
cd examples/spring-boot-demo
mvn package
java -jar target\lifecore-spring-demo-0.1.0-SNAPSHOT.jar
~~~

然后：

~~~powershell
$wc = New-Object System.Net.WebClient
[System.Text.Encoding]::UTF8.GetString($wc.DownloadData('http://127.0.0.1:8380/lifecore/info'))
~~~

用 `WebClient` 取字节再按 UTF-8 解码，是为了避开 PowerShell 对 `application/json`
不带 charset 时的默认解码——直接 `Invoke-RestMethod` 会把中文显示成乱码，
那是客户端的显示问题，不是服务端返回错了。

## 2026-12-01 实测输出

~~~text
/lifecore/ping    {"status":"ok","role":"assistant","workspace":"D:\\mathlife\\examples\\spring-boot-demo"}
/lifecore/config  boundWorkspace "." -> boundWorkspaceAbsolute "D:\\mathlife\\examples\\spring-boot-demo"
                  agentWorkspace "D:\\mathlife\\examples\\spring-boot-demo"
                  workspaceOrigins ["Config resource 'class path resource [application.yml]' -> ."]
/lifecore/tools   count 24，含 list_dir(AUTO)、write_file(CONFIRM)、run_command(CONFIRM) 等
~~~

## 两个坑

**`jackson-annotations` 要抬到 2.21**：核心用 Jackson 3，而 Boot 3.2 把这个包钉在 2.15.4，
缺 `JsonSerializeAs`。pom 里已经写好覆盖和注释。

**`lifecore.workspace` 别写成 `Path` 直接绑定**：Spring 会把 `.` 当 classpath 资源解析，
fat jar 里会落到 Tomcat 临时目录。starter 已经在 `LifeCoreProperties.resolve()` 里自己解析，
这个 demo 用 `workspace: .` 就是回归用例。

## 为什么没有聊天端点

真实对话要 API Key，那不该由示例应用决定。这个 demo 的职责边界是"装配正确、围栏正确"，
能聊天是宿主应用的事。
