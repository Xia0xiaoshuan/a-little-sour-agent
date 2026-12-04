package life.spf.spring;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

/**
 * {@code application.yml} 里的 {@code lifecore.*} 配置。
 *
 * <p>只暴露真正需要应用决定的东西：数据目录、工作区、模型、角色、无人值守时的审批策略。
 * 能力本身（工具、角色、定时任务）留在数据目录里，由用户和智能体自己维护——配置项越少，
 * 部署到不同项目时越不容易出错。
 *
 * <p>两个目录刻意声明成 {@link String} 而不是 {@link Path}。原因是 Spring Boot 在把
 * 字符串绑定成 {@code Path} 时会走"资源解析"这条路：{@code lifecore.workspace: .}
 * 被当成一个 classpath 资源去解析，打成可执行 jar 之后解析结果会落到
 * {@code tomcat-docbase.<端口>.<随机数>} 这样的临时目录上，
 * 于是智能体的工作区围栏圈住的是临时目录，而不是应用所在的项目目录。这个错误是静默的：
 * 应用能正常启动，配置看上去也对，只有把解析出来的路径打印出来才会发现。
 * 现在改成收字符串、自己解析（见 {@link #resolve}），相对路径一律相对应用工作目录。
 */
@ConfigurationProperties(prefix = "lifecore")
public record LifeCoreProperties(
    String dataDirectory,
    String workspace,
    String model,
    String role,
    boolean autoStartScheduler,
    Approval approval,
    Limits limits) {

    public LifeCoreProperties {
        if (model == null || model.isBlank())
            model = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-v4-pro");
        if (role == null || role.isBlank()) role = "assistant";
        if (approval == null) approval = Approval.DENY;
        if (limits == null) limits = new Limits(null, null, null);
    }

    /** 无人值守时的审批策略：DENY 只允许只读工具，ALLOW 允许硬红线之外的一切。 */
    public enum Approval { DENY, ALLOW }

    /** 单轮预算。留空则用核心默认值。 */
    public record Limits(Integer maxSteps, Integer historyMessages, Integer maxToolResultChars) {

        public Limits {
            if (maxSteps != null && maxSteps < 1) throw new IllegalArgumentException("max-steps 至少为 1");
            if (historyMessages != null && historyMessages < 0)
                throw new IllegalArgumentException("history-messages 不能为负");
            if (maxToolResultChars != null && maxToolResultChars < 500)
                throw new IllegalArgumentException("max-tool-result-chars 过小");
        }
    }

    /** 数据目录的最终路径。留空时用 {@code .lifetwin}。 */
    public Path dataPath() {
        return resolve(dataDirectory, ".lifetwin");
    }

    /** 工作区（工具围栏）的最终路径。留空时用应用工作目录。 */
    public Path workspacePath() {
        return resolve(workspace, ".");
    }

    /**
     * 把配置里的路径解析成绝对路径。
     *
     * <p>相对路径相对应用的工作目录（{@code user.dir}）解析，绝对路径原样返回。
     * 这里不碰 Spring 的资源解析器，所以在普通目录、可执行 jar、容器里行为一致。
     */
    static Path resolve(String raw, String fallback) {
        String text = raw == null || raw.isBlank() ? fallback : raw.strip();
        Path path = Path.of(text);
        if (!path.isAbsolute()) path = Path.of(System.getProperty("user.dir", ".")).resolve(path);
        return path.normalize();
    }
}
