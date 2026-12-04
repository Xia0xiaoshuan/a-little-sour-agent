package life.spf.agent;

/**
 * Service-provider interface for adding capabilities without touching the core.
 *
 * <p>Discovered with {@link java.util.ServiceLoader}, so a JAR on the classpath that declares
 * {@code META-INF/services/life.spf.agent.ToolProvider} extends the agent with no framework, no
 * reflection and no configuration file. A provider that throws while registering is skipped rather
 * than allowed to break agent construction — a broken plugin must not take the whole assistant down.
 *
 * <p>Providers inherit the same rules as built-ins: a tool they register is declared with a risk tier,
 * passes through the same gate, and can be narrowed away by a role.
 */
public interface ToolProvider {
    /** Short prefix used in logs and the capability page, e.g. {@code "jira"}. */
    String namespace();

    /** Register this provider's tools. Names must be unique across all providers. */
    void registerInto(ToolRegistry registry);
}
