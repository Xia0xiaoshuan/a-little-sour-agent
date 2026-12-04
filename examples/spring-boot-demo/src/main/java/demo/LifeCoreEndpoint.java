package demo;

import life.spf.LifeAgent;
import life.spf.Role;
import life.spf.Scheduler;
import life.spf.agent.ToolSpec;
import life.spf.spring.LifeCoreProperties;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读探针：把 starter 装出来的东西原样报出来，方便用 curl 验证自动装配到底成没成。
 *
 * <p>刻意不触发任何模型调用，也不执行写操作——这个 Demo 的目的是"证明装配正确"，
 * 不是"证明能聊天"。真实对话需要 API Key，那一步留给宿主应用自己决定。
 */
@RestController
@RequestMapping("/lifecore")
public class LifeCoreEndpoint {

    private final LifeAgent agent;
    private final ObjectProvider<Scheduler> scheduler;
    private final LifeCoreProperties properties;
    private final Environment environment;

    public LifeCoreEndpoint(LifeAgent agent, ObjectProvider<Scheduler> scheduler,
                            LifeCoreProperties properties, Environment environment) {
        this.agent = agent;
        this.scheduler = scheduler;
        this.properties = properties;
        this.environment = environment;
    }

    @GetMapping("/ping")
    public Map<String, Object> ping() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("role", agent.role().id());
        body.put("workspace", agent.workspace().toString());
        return body;
    }

    @GetMapping("/tools")
    public Map<String, Object> tools() {
        List<Map<String, Object>> items = agent.tools().all().stream()
            .map(this::describe)
            .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", items.size());
        body.put("tools", items);
        return body;
    }

    @GetMapping("/info")
    public Map<String, Object> info() {
        Role role = agent.role();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roleId", role.id());
        body.put("roleName", role.name());
        body.put("roleTools", role.tools());
        body.put("roleCanDelegate", role.canDelegate());
        body.put("roleMaxSteps", role.maxSteps());
        body.put("agentTools", agent.tools().names());
        body.put("allToolCount", agent.allTools().names().size());
        body.put("schedulerPresent", scheduler.getIfAvailable() != null);
        body.put("maxSteps", agent.loop().config().maxSteps());
        body.put("historyMessages", agent.loop().config().historyMessages());
        body.put("memoryScope", safeScope());
        return body;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userDir", System.getProperty("user.dir"));
        body.put("boundWorkspace", properties.workspace());
        body.put("boundWorkspaceAbsolute", properties.workspacePath().toString());
        body.put("boundDataDirectory", properties.dataDirectory());
        body.put("resolvedDataPath", properties.dataPath().toString());
        body.put("agentWorkspace", agent.workspace().toString());
        body.put("env.lifecore.workspace", environment.getProperty("lifecore.workspace"));
        body.put("env.lifecore.data-directory", environment.getProperty("lifecore.data-directory"));

        // 找出到底哪个属性源提供了 lifecore.workspace —— 值被莫名改掉时必须能定位到源头
        List<String> origins = new ArrayList<>();
        if (environment instanceof ConfigurableEnvironment configurable) {
            for (var source : configurable.getPropertySources()) {
                if (source instanceof EnumerablePropertySource<?> enumerable
                        && enumerable.containsProperty("lifecore.workspace")) {
                    origins.add(source.getName() + " -> " + enumerable.getProperty("lifecore.workspace"));
                }
            }
        }
        body.put("workspaceOrigins", origins);
        return body;
    }

    private Map<String, Object> describe(ToolSpec spec) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", spec.name());
        item.put("risk", spec.risk().name());
        item.put("description", spec.description());
        return item;
    }

    private String safeScope() {
        try {
            return agent.scope();
        } catch (Exception failure) {
            return "（读取失败：" + failure.getMessage() + "）";
        }
    }
}
