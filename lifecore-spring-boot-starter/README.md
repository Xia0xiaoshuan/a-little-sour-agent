# LifeCore Spring Boot Starter（可选模块）

把 LifeCore 智能体接进一个 Spring Boot 应用。**核心不依赖 Spring**，这个模块只是适配层：
只有需要 Spring 的应用才引它。

## 用法

先在仓库根目录把核心装进本地仓库（只需一次）：

~~~powershell
.\tools\...  # 或直接：
mvn -o install -DskipTests
~~~

然后引入 starter：

~~~xml
<dependency>
  <groupId>life.spf</groupId>
  <artifactId>lifecore-spring-boot-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
~~~

~~~yaml
lifecore:
  data-directory: .lifetwin        # 记忆库、审计、定时任务都在这里；相对路径按应用工作目录解析
  workspace: D:/my-project         # 智能体能读写的工作区；也可以写 . 表示应用工作目录
  role: coder                      # assistant / coder / researcher，或自定义角色
  model: deepseek-v4-pro
  approval: DENY                   # 无人值守时：DENY 只允许只读，ALLOW 放开到硬红线之外
  auto-start-scheduler: true       # 启动时恢复定时任务
  limits:
    max-steps: 40
    history-messages: 40
    max-tool-result-chars: 24000
~~~

注入即可用：

~~~java
@Service
public class ReportService {
    private final LifeAgent agent;

    public ReportService(LifeAgent agent) { this.agent = agent; }

    String summarise(String question) throws Exception {
        return agent.ask("report", "deepseek-v4-pro", question).text();
    }
}
~~~

## 覆盖点

| 想做的事 | 怎么做 |
|---|---|
| 用自己的模型 | 暴露一个 `life.spf.model.ChatModel` Bean，starter 优先用它 |
| 完全接管 | 自己暴露 `LifeAgent` Bean，自动装配会退让 |
| 加自定义工具 | 实现 `life.spf.agent.ToolProvider` 并声明 `META-INF/services/life.spf.agent.ToolProvider` |
| 换角色 | 改 `lifecore.role`，或在运行时 `agent.withRole(role)` |
| 监听定时任务结果 | 注入 `Scheduler` 并 `scheduler.listener(...)` |

## 审批策略

`approval: DENY` 意味着无人值守时所有 `CONFIRM` 级工具（写文件、执行命令、改自己）一律被拒绝并
记录在工具结果里。定时任务另有**按任务白名单**：任务声明了 `allowed_tools` 才放行对应的写工具。

需要人在场时应使用工作台或 CLI，它们提供逐条审批；不要为了省事把 `approval` 设成 `ALLOW`。

## 两个必须知道的坑

这两条都是真实启动一次才发现的，写在这里省得别人再踩。

**一、`jackson-annotations` 版本要让宿主抬到 2.21。** 核心用的是 Jackson 3
（`tools.jackson.*`），而 Jackson 3 的 databind 仍然依赖
`com.fasterxml.jackson.core:jackson-annotations`，只是要求更新的版本。
Spring Boot 3.2 的依赖管理把它钉在 2.15.4，缺少 `JsonSerializeAs`，
应用启动时抛 `ClassNotFoundException: com.fasterxml.jackson.annotation.JsonSerializeAs`。
在宿主应用里显式指定即可（实测 2.15.4 到 2.20 都没有这个类，2.21 起才有）：

~~~xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-annotations</artifactId>
      <version>2.21</version>
    </dependency>
  </dependencies>
</dependencyManagement>
~~~

**二、`data-directory` 和 `workspace` 传相对路径是安全的，但不要再改动它们的解析方式。**
这两个配置项在 starter 里声明成字符串、由 `LifeCoreProperties.resolve()` 自己解析，
相对路径一律相对应用工作目录。之所以不用 `java.nio.file.Path` 直接绑定，是因为
Spring Boot 会把字符串按"资源"去解析：`lifecore.workspace: .` 会被当成 classpath 资源，
打成可执行 jar 后解析结果落到 `tomcat-docbase.<端口>.<随机数>` 这样的临时目录，
于是智能体的工作区围栏圈住的是临时目录而不是项目目录。这个错误是静默的——
应用照常启动，配置看上去也对。回归测试见 `LifeCorePropertiesTest`。

## 现状

模块已在真实 Spring Boot 3.2.10 应用里启动验证过（2026-12-01）：
`examples/spring-boot-demo` 打 fat jar 后可直接 `java -jar` 启动，
`/lifecore/ping`、`/lifecore/info`、`/lifecore/tools`、`/lifecore/config` 四个只读端点
能报出角色、24 个工具及其风险级别、解析后的工作区与数据目录。
验证过程中修掉了三个缺陷：核心把 Spring AI 自动配置漏进宿主应用导致启动即崩、
核心用了 Jackson 3 却没声明依赖、以及上面第二条的路径解析。

