package life.spf.spring;

import life.spf.LifeAgent;
import life.spf.Role;
import life.spf.Scheduler;
import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.model.ChatModel;
import life.spf.model.DeepSeek;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 自动装配一个 {@link LifeAgent}。
 *
 * <p>三件事刻意做成"可覆盖"：应用提供自己的 {@link ChatModel} Bean 就用应用的；提供自己的
 * {@link LifeAgent} Bean 就完全接管；都没有才用官方 DeepSeek 适配器。这样 starter 既能开箱即用，
 * 也不会和宿主应用已有的模型配置打架。
 */
@AutoConfiguration
@EnableConfigurationProperties(LifeCoreProperties.class)
public class LifeCoreAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public LifeAgent lifeCoreAgent(LifeCoreProperties properties, ObjectProvider<ChatModel> models)
            throws Exception {
        Path data = properties.dataPath();
        Path workspace = properties.workspacePath();
        Files.createDirectories(data);
        if (!Files.isDirectory(workspace))
            throw new IllegalStateException("lifecore.workspace 不是目录: " + workspace);

        ChatModel model = models.getIfAvailable(DeepSeek::new);
        Role role = LifeAgent.resolveRole(data, properties.role());
        Gate.Confirmer confirmer = properties.approval() == LifeCoreProperties.Approval.ALLOW
            ? Gate.ALLOW_ALL : Gate.DENY_ALL;

        var limits = properties.limits();
        var defaults = AgentLoop.Config.defaults();
        var config = new AgentLoop.Config(
            limits.maxSteps() == null ? defaults.maxSteps() : limits.maxSteps(),
            limits.historyMessages() == null ? defaults.historyMessages() : limits.historyMessages(),
            limits.maxToolResultChars() == null ? defaults.maxToolResultChars() : limits.maxToolResultChars());

        LifeAgent agent = LifeAgent.open(data, workspace, model, properties.model(), confirmer, config, role);
        if (properties.autoStartScheduler() && agent.scheduler() != null) agent.scheduler().start();
        return agent;
    }

    /** 定时任务执行器单独暴露，方便应用监听运行结果或手动触发。 */
    @Bean
    @ConditionalOnMissingBean
    public Scheduler lifeCoreScheduler(LifeAgent agent) {
        Scheduler scheduler = agent.scheduler();
        if (scheduler == null)
            throw new IllegalStateException("当前角色不允许管理定时任务，请把 lifecore.role 换成一个可以调度的角色");
        return scheduler;
    }
}
