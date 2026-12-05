package life.spf;

import life.spf.agent.*;
import life.spf.model.ChatModel;
import life.spf.selfdev.SelfDev;
import life.spf.selfdev.SelfTools;
import life.spf.tools.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Assembles a running agent for one role: workspace fence, tool set, risk gate, context engine,
 * durable transcript.
 *
 * <p>The tool list is explicit rather than discovered — a capability that cannot be found in
 * {@link #buildAllTools} does not exist. A role then narrows that list by name, and a child agent is
 * narrowed again to a gate that refuses everything requiring human approval, which is what makes
 * delegation safe to hand to a model.
 */
public final class LifeAgent implements AutoCloseable {
    private final LifeTwinRuntime runtime;
    private final Memory memory;
    private final Path workspace;
    private final String scope;
    private final Path data;
    private final ChatModel model;
    private final String modelId;
    private final AgentLoop.Config config;
    private final ToolRegistry allTools;
    private final ToolRegistry tools;
    private final AgentLoop loop;
    private final Role role;
    private final RoleStore roles;
    private final int depth;
    private final boolean ownsRuntime;
    private final Scheduler scheduler;
    private final Gate.Confirmer confirmer;
    private final ToolMastery masteryStore;
    private final life.spf.agent.Mastery mastery;
    private volatile Progress progress = Progress.NONE;
    /** 插件装载器：智能体关闭时要把 jar 句柄放掉，否则用户换不掉插件。 */
    private final life.spf.ext.Extensions extensions;

    /** 同一个「工具 + 参数」被人工批准到这么多次之后，下一次不再问。 */
    static final int MASTERY_THRESHOLD = 3;

    private LifeAgent(LifeTwinRuntime runtime, Memory memory, Path workspace, String scope, Path data,
                      ChatModel model, String modelId, AgentLoop.Config config, ToolRegistry allTools,
                      ToolRegistry tools, AgentLoop loop, Role role, RoleStore roles, int depth,
                      boolean ownsRuntime, Scheduler scheduler, Gate.Confirmer confirmer,
                      ToolMastery masteryStore, life.spf.agent.Mastery mastery,
                      life.spf.ext.Extensions extensions) {
        this.runtime = runtime;
        this.memory = memory;
        this.workspace = workspace;
        this.scope = scope;
        this.data = data;
        this.model = model;
        this.modelId = modelId;
        this.config = config;
        this.allTools = allTools;
        this.tools = tools;
        this.loop = loop;
        this.role = role;
        this.roles = roles;
        this.depth = depth;
        this.ownsRuntime = ownsRuntime;
        this.scheduler = scheduler;
        this.confirmer = confirmer;
        this.masteryStore = masteryStore;
        this.mastery = mastery == null ? life.spf.agent.Mastery.NONE : mastery;
        this.extensions = extensions;
    }

    /**
     * The same agent wearing a different role: same runtime, same memory, a re-filtered tool set and a
     * new persona. Cheap enough to switch per message, which is what makes roles usable rather than
     * ceremonial.
     */
    public LifeAgent withRole(Role next) throws Exception {
        Role target = next == null ? Role.ASSISTANT : next;
        var filtered = allTools.filter(tool -> target.allows(tool.name()));
        var context = new LifeContext(memory, scope, model, modelId, workspace,
            LifeContext.windowFromEnvironment(), target);
        var capped = new AgentLoop.Config(Math.min(config.maxSteps(), target.maxSteps()),
            config.historyMessages(), config.maxToolResultChars());
        var loop = new AgentLoop(model, filtered, new Gate(confirmer, mastery),
            new MemoryTranscript(memory, scope), context, capped, data.resolve("spill"));
        return new LifeAgent(runtime, memory, workspace, scope, data, model, modelId, capped,
            allTools, filtered, loop, target, roles, depth, false, null, confirmer,
            null, mastery, null);
    }

    /**
     * 给插件的「写一段文字」入口：只做一次纯补全，不带工具、不留轨迹。
     *
     * <p>插件拿不到工具列表，所以它写出来的永远只是草稿——发不发仍由人确认。
     */
    private static CoreExtensionContext.Composer composeWith(ChatModel model, String defaultModel) {
        if (model == null) return null;
        return (modelId, input, instruction) -> {
            String chosen = modelId == null || modelId.isBlank() ? defaultModel : modelId;
            var messages = java.util.List.of(
                life.spf.model.ChatMessage.system(instruction == null ? "" : instruction),
                life.spf.model.ChatMessage.user(input == null ? "" : input));
            var reply = model.chat(chosen, messages, java.util.List.of());
            return reply == null ? "" : reply.text();
        };
    }

    public static LifeAgent open(Path data, Path workspace, ChatModel model, String modelId,
                                 Gate.Confirmer confirmer) throws Exception {
        return open(data, workspace, model, modelId, confirmer, AgentLoop.Config.defaults(), Role.ASSISTANT);
    }

    public static LifeAgent open(Path data, Path workspace, ChatModel model, String modelId,
                                 Gate.Confirmer confirmer, AgentLoop.Config config) throws Exception {
        return open(data, workspace, model, modelId, confirmer, config, Role.ASSISTANT);
    }

    public static LifeAgent open(Path data, Path workspace, ChatModel model, String modelId,
                                 Gate.Confirmer confirmer, AgentLoop.Config config, Role role)
            throws Exception {
        return open(data, workspace, model, modelId, confirmer, config, role, null);
    }

    /**
     * 同上，外加一层「额外工具」注册。
     *
     * <p>工作台在 QQ 可用时用它把自己那套发消息的工具注册进来——原来那套工具只在
     * {@code qq listen} 进程里存在，于是同一个工作流在对话里会「缺少工具」。
     */
    public static LifeAgent open(Path data, Path workspace, ChatModel model, String modelId,
                                 Gate.Confirmer confirmer, AgentLoop.Config config, Role role,
                                 java.util.function.Consumer<ToolRegistry> extraTools)
            throws Exception {
        Path root = workspace.toRealPath();
        Files.createDirectories(data);
        var runtime = new LifeTwinRuntime(data);
        return assemble(runtime, root, data, model, modelId, confirmer, config,
            role == null ? Role.ASSISTANT : role, 0, true, extraTools);
    }

    /**
     * 复用调用方已有的存储 owner：工作台、定时任务都走这条。
     *
     * <p>原来这条路径每次都会 {@code new LifeTwinRuntime(data)}——于是同一个数据目录上并存
     * 两个 Memory、两条连接，而 {@code synchronized(runtime)} 锁的是本进程里另一个对象，
     * 提供的是零互斥的虚假安全感（P-03）。现在存储是传进来的那一个。
     */
    public static LifeAgent open(life.spf.ext.Store store, Path data, Path workspace, ChatModel model, String modelId,
                                 Gate.Confirmer confirmer, AgentLoop.Config config, Role role)
            throws Exception {
        Path root = workspace.toRealPath();
        Files.createDirectories(data);
        return assemble(new LifeTwinRuntime(store), root, data, model, modelId, confirmer, config,
            role == null ? Role.ASSISTANT : role, 0, false, null);
    }

    private static LifeAgent assemble(LifeTwinRuntime runtime, Path root, Path data, ChatModel model,
                                      String modelId, Gate.Confirmer confirmer, AgentLoop.Config config,
                                      Role role, int depth, boolean ownsRuntime) throws Exception {
        return assemble(runtime, root, data, model, modelId, confirmer, config, role, depth, ownsRuntime, null);
    }

    private static LifeAgent assemble(LifeTwinRuntime runtime, Path root, Path data, ChatModel model,
                                      String modelId, Gate.Confirmer confirmer, AgentLoop.Config config,
                                      Role role, int depth, boolean ownsRuntime,
                                      java.util.function.Consumer<ToolRegistry> extraTools) throws Exception {
        var memory = runtime.store();
        String scope = memory.projectScope(root.toString());
        // 掌握度只给根智能体：被委派出去的子智能体不继承任何"已经批准过"的信任，
        // 否则一次授权会顺着委派链扩散到子任务里。
        life.spf.agent.Mastery mastery = life.spf.agent.Mastery.NONE;
        ToolMastery store = null;
        if (depth == 0) {
            try {
                // 掌握度表在同一个 owner 上（不再自己开连接）；所以谁创建的 owner 谁负责关它。
                store = new ToolMastery(runtime.database(), scope, MASTERY_THRESHOLD);
                mastery = store;
            } catch (Exception ignored) {
                // 掌握度存不起来就退化成"每次都问"。这是唯一安全的方向。
                mastery = life.spf.agent.Mastery.NONE;
                store = null;
            }
        }
        var gate = new Gate(confirmer, mastery);
        var tooling = buildAllTools(runtime, root, data, model, modelId, role, depth, gate, mastery);
        var all = tooling.registry();
        var roleStore = new RoleStore(memory);

        // Delegation needs the agent that owns it, so register it through a one-slot holder.
        var holder = new LifeAgent[1];
        // 计划清单对每个智能体都开放：它是"让用户看见"的通道，不该被角色白名单挡掉。
        new PlanTools(() -> holder[0]).registerInto(all);
        // 记忆与待办：智能体得能自己记、自己勾，否则「回头提醒你」只是一句空话。
        new MemoryTools(memory, scope).registerInto(all);
        if (role.canDelegate() && depth == 0) {
            new DelegateTools((childRole, maxSteps) -> holder[0].subAgent(childRole, maxSteps),
                roleStore, modelId, true).registerInto(all);
            new TeamTools(() -> holder[0], new AgentStore(memory), modelId).registerInto(all);
        }
        // 外部注入的工具（工作台在 QQ 可用时注册发消息工具）。放在角色过滤之前，
        // 所以角色白名单对它同样有效——不会因为「额外」就绕过权限。
        if (extraTools != null) {
            try {
                extraTools.accept(all);
            } catch (RuntimeException broken) {
                // 额外工具装不上不该让智能体起不来，但要留痕。
                System.getLogger("life.spf.LifeAgent").log(System.Logger.Level.WARNING,
                    "额外工具注册失败：" + broken);
            }
        }

        var filtered = all.filter(tool -> role.allows(tool.name()));
        var context = new LifeContext(memory, scope, model, modelId, root,
            LifeContext.windowFromEnvironment(), role);
        var capped = new AgentLoop.Config(Math.min(config.maxSteps(), role.maxSteps()),
            config.historyMessages(), config.maxToolResultChars());
        var loop = new AgentLoop(model, filtered, gate,
            new MemoryTranscript(memory, scope), context, capped, data.resolve("spill"));

        var agent = new LifeAgent(runtime, memory, root, scope, data, model, modelId, capped,
            all, filtered, loop, role, roleStore, depth, ownsRuntime, tooling.scheduler(), confirmer,
            store, mastery, tooling.extensions());
        holder[0] = agent;
        return agent;
    }

    /**
     * Every capability this system has. Roles narrow this list; nothing else adds to it.
     *
     * @return the registry plus the scheduler when this agent may manage recurring jobs
     */
    private record Tooling(ToolRegistry registry, Scheduler scheduler, life.spf.ext.Extensions extensions) { }

    private static Tooling buildAllTools(LifeTwinRuntime runtime, Path root, Path data,
                                         ChatModel model, String modelId, Role role, int depth, Gate gate,
                                         life.spf.agent.Mastery mastery)
            throws Exception {
        var fence = new Workspace(root, data.resolve("trash"));
        var registry = new ToolRegistry();
        var memory = runtime.store();
        String scope = memory.projectScope(root.toString());
        new FsTools(fence).registerInto(registry);
        new ShellTools(fence).registerInto(registry);
        new NetTools(fence).registerInto(registry);
        new VisionTools(fence).registerInto(registry);
        new CodeTools(fence, runtime.javaSymbols()).registerInto(registry);
        new GitHubTools().registerInto(registry);
        // Self-modification targets this repository, not the folder the user happens to be working in.
        new SelfTools(new SelfDev(root, SelfDev.processRunner(root))).registerInto(registry);
        // Pluggable workflows: files in workflows/*.json, executed through the same gate.
        new WorkflowTools(root, registry, gate, role, List.of("*"), () -> {
            try {
                return new RoleStore(runtime.store()).all().stream().map(Role::id).toList();
            } catch (Exception unreadable) {
                // 读不到角色库就让 workflow_create 退回内置清单，不能因此让它完全不可用
                return List.of();
            }
        }).registerInto(registry);

        // 工作树：跨轮次、跨重启地把一件长任务做完。它只改数据目录里的运行记录，
        // 不碰项目文件、不发消息，所以和 workflow_* 一样放在角色过滤之前——
        // 角色白名单对它同样有效，真正有后果的动作仍在各节点自己的工具调用里过风险门。
        //
        // 驱动器也一起接上：tree_drive 让树自己往前推，而不是每一步都由人喊一句 done。
        // 它仍然受三重约束——节点声明的工具才可用、当前角色的白名单才算数（role::allows）、
        // 需要人确认的调用一律停下（TreeStep 里的确认回调永不批准）。
        new TreeTools(data, root, treeDriver(model, modelId, registry, gate, mastery, role, data, "智能体"))
            .registerInto(registry);

        // 学习回路之一（学习通作业）：树负责「轮到哪一步」，这四个工具负责每一步真的动一下手。
        // 它们只读本地作业记录、只写本地初稿账本——没有任何提交入口，「绝不代交」是靠没有那条路实现的。
        var courseworkWriter = composeWith(model, modelId);
        new HomeworkLoop(data, () -> new Coursework(runtime, root).list().stream()
                .map(Coursework.Entry::assignment).toList(),
            courseworkWriter == null
                // 没有模型的进程（纯命令行 tree 命令）：起草这一步说不清，就不假装能写。
                ? (chosen, input, instruction) -> {
                    throw new UnsupportedOperationException("当前进程没有可用模型，初稿请在 workbench 里起草");
                }
                : courseworkWriter::compose,
            modelId).registerInto(registry);

        Scheduler scheduler = null;
        if (depth == 0 && role.allows("schedule_manage")) {
            // 定时任务和本体共用同一个存储 owner：原来它自己开 JobStore、每次运行又新开一个 runtime。
            scheduler = new Scheduler(runtime.database(), data, root, model, modelId);
            new ScheduleTools(scheduler).registerInto(registry);
        }

        // 插件：classpath 上的（开发期随本体编译）和 extensions/lib/*.jar 里的（用户直接丢进来的）
        // 走同一条缝，注册的工具照样声明风险、照样过门、照样能被角色白名单挡掉。
        var extensions = life.spf.ext.Extensions.load(root.resolve("extensions"));
        for (var provider : java.util.ServiceLoader.load(ToolProvider.class)) {
            try {
                provider.registerInto(registry);
            } catch (RuntimeException | LinkageError broken) {
                // One bad plugin must not prevent the agent from starting.
            }
        }
        for (var entry : extensions.loaded()) {
            for (var provider : entry.providers()) {
                try {
                    provider.registerInto(registry);
                } catch (RuntimeException | LinkageError broken) {
                    System.getLogger("life.spf.LifeAgent").log(System.Logger.Level.WARNING,
                        "插件 " + entry.jar() + " 注册失败：" + broken);
                }
            }
        }
        // 启动渠道插件：给它们窄上下文（数据目录/项目/scope/Facts/注册表/日志），
        // 失败了只影响那个插件——本体照常起来。
        // 风险门也一起交出去，但只以 Guard 这个单向端口露面：插件自己驱动 ActionLoop 时，
        // 内核否决的步骤就跑不出去（原来 QQ 回复那条路绕过了 Gate，见 §I5）。
        for (var extension : extensions.extensions()) {
            try {
                extensions.start(extension, new CoreExtensionContext(extension.id(),
                    data, root, scope, memory, registry, composeWith(model, modelId), gate));
            } catch (Throwable broken) {
                System.getLogger("life.spf.LifeAgent").log(System.Logger.Level.WARNING,
                    "插件 " + extension.id() + " 启动失败（其余功能不受影响）：" + broken);
            }
        }
        for (var failure : extensions.failures()) {
            // 装不上必须留痕：悄悄失败会让用户以为插件生效了。
            System.getLogger("life.spf.LifeAgent").log(System.Logger.Level.WARNING,
                "插件 " + failure.jar() + " 没装上：" + failure.reason());
        }
        return new Tooling(registry, scheduler, extensions);
    }

    /** Resolve a configured role id without holding a runtime open. */
    public static Role resolveRole(Path dataDirectory, String roleId) throws Exception {
        String wanted = roleId == null || roleId.isBlank() ? "assistant" : roleId;
        try (var runtime = new LifeTwinRuntime(dataDirectory)) {
            var available = new RoleStore(runtime.store()).all();
            return available.stream().filter(role -> role.id().equals(wanted)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("没有这个角色：" + wanted
                    + "。可用：" + String.join("、", available.stream().map(Role::id).toList())));
        }
    }

    /** A child investigator: same store, own session, its own role, and no ability to ask a human. */
    LifeAgent subAgent(Role childRole, int maxSteps) throws Exception {
        return spawn(null, childRole, maxSteps, Gate.DENY_ALL);
    }

    /**
     * Spawn a child agent. {@code profile} binds it to one agent identity (and therefore to its own
     * workflow shortlist); {@code confirmer} decides whether it may use tools that need approval.
     */
    LifeAgent spawn(AgentProfile profile, Role childRole, int maxSteps, Gate.Confirmer confirmer)
            throws Exception {
        if (depth >= 1) throw new IllegalStateException("子智能体不能再派生下一层");
        Role target = childRole == null ? Role.RESEARCHER : childRole;
        // Workflow tools are re-registered per child so its playbook is the one it was assigned.
        // 工作树运行记录也不交给子智能体：子任务不该去推进（甚至收回）父任务的那条运行。
        var filtered = allTools.filter(tool -> target.allows(tool.name())
            && !tool.name().equals("delegate") && !tool.name().equals("team_run")
            && !tool.name().startsWith("workflow_") && !tool.name().startsWith("tree_"));
        // A read-only agent gets a gate that refuses writes outright — purpose text is not enforcement.
        var childGate = new Gate(profile != null && profile.readOnly() ? Gate.DENY_ALL : confirmer);
        var playbook = profile == null ? List.of("*") : profile.workflows();
        new WorkflowTools(workspace, filtered, childGate, target, playbook).registerInto(filtered);

        String childModel = life.spf.agent.ExecutionModel.current(modelId);
        var context = new LifeContext(memory, scope, model, childModel, workspace,
            LifeContext.windowFromEnvironment(), target);
        var childConfig = new AgentLoop.Config(Math.max(1, maxSteps),
            Math.min(config.historyMessages(), 8), config.maxToolResultChars());
        var loop = new AgentLoop(model, filtered, childGate,
            new MemoryTranscript(memory, scope), context, childConfig, data.resolve("spill"));
        return new LifeAgent(runtime, memory, workspace, scope, data, model, childModel, childConfig,
            allTools, filtered, loop, target, roles, depth + 1, false, null, confirmer,
            null, life.spf.agent.Mastery.NONE, null);
    }

    /**
     * 工作树的驱动器：树说「现在轮到谁」，这一步由模型用**该节点声明的**工具做完。
     *
     * <p>命令行 {@code tree drive}、工作台的「让它自己往前推」和智能体的 {@code tree_drive} 都从这里拿，
     * 三条入口因此有同一套预算、同一把租约、同一条「需要人确认就停下」的规矩——
     * 一个功能三处各写一遍的话，它们迟早会在某一条上偷偷变成自动放行。
     *
     * <p>配方只有这几样：模型（会问它「这一步怎么做」）、工具表（角色白名单照旧生效）、
     * 内核风险门（判定只有一个出口）、掌握度（人工攒下的批准仍然放行，但驱动器不会替人拒绝）。
     */
    public life.spf.tree.TreeDriver treeDriver() {
        return treeDriver("智能体");
    }

    /**
     * 同上，但记下**是哪个入口**在推（「命令行」「工作台」「智能体」）。
     *
     * <p>这句话会写进运行记录的租约里，于是两个界面同时点「往前推」时，被拒绝的那一方读得到
     * 「现在是命令行在推」。三个入口共用一份配方，但「谁在推」必须分得清——不然这句拒绝
     * 就退化成了「有人正在推」，而人真正想知道的是「哪个我先去关掉」。
     */
    public life.spf.tree.TreeDriver treeDriver(String who) {
        return treeDriver(model, modelId, allTools, new Gate(confirmer, mastery), mastery, role, data, who);
    }

    private static life.spf.tree.TreeDriver treeDriver(ChatModel model, String modelId, ToolRegistry tools,
                                                       Gate gate, life.spf.agent.Mastery mastery,
                                                       Role role, Path data, String who) {
        var step = new TreeStep(model, modelId, tools, gate, mastery, data.resolve("spill"), role::allows);
        return new life.spf.tree.TreeDriver(new life.spf.tree.RunStore(data), step, who,
            java.time.Clock.systemUTC());
    }

    /** 掌握度记录（只有根智能体有），配置页用它列出「已放行过哪些调用」并支持撤销。 */
    public ToolMastery masteryStore() { return masteryStore; }

    /** The recurring-job runner, available only on a root agent whose role may schedule. */
    public Scheduler scheduler() { return scheduler; }

    public AgentLoop.Outcome ask(String session, String modelId, String question) throws Exception {
        return loop.run(session, modelId, question);
    }

    /** The tools this role may actually call. */
    public ToolRegistry tools() { return tools; }

    /** Everything registered, before the role narrowed it — for the capability page. */
    public ToolRegistry allTools() { return allTools; }

    public Role role() { return role; }

    /** 已装载的渠道插件；没有插件时是空列表。入口层（命令分发/兜底路由）用它。 */
    public java.util.List<life.spf.ext.Extension> extensions() {
        return extensions == null ? java.util.List.of() : extensions.extensions();
    }

    RoleStore roleStore() { return roles; }

    public Path workspace() { return workspace; }

    public AgentLoop loop() { return loop; }

    public Memory memory() { return memory; }

    public String scope() throws Exception { return memory.projectScope(workspace.toString()); }

    /** Interactive approval: shows exactly what would run, then asks. */
    public static Gate.Confirmer consoleConfirmer(BufferedReader input, PrintStream output) {
        return (tool, arguments, reason) -> {
            output.println();
            output.println("── 需要确认 ─────────────────────────────");
            output.println("工具：" + tool);
            output.println("原因：" + reason);
            output.println("参数：" + abbreviate(arguments, 600));
            output.print("执行吗？[y/N] ");
            output.flush();
            String line = input.readLine();
            if (line == null) return false;
            String answer = line.strip().toLowerCase(Locale.ROOT);
            return answer.equals("y") || answer.equals("yes") || answer.equals("是");
        };
    }

    /** Non-interactive approval policy: allow everything that is not a hardline floor. */
    public static Gate.Confirmer allowAll() { return Gate.ALLOW_ALL; }

    public static Gate.Confirmer denyAll() { return Gate.DENY_ALL; }

    /**
     * Pre-authorise a named set of tools. Read-only tools never ask anyway, so this is how a headless run
     * says "yes, you may run these specific commands" instead of failing every confirmation at EOF.
     */
    public static Gate.Confirmer allowList(java.util.Collection<String> allowed) {
        var names = java.util.Set.copyOf(allowed);
        return (tool, arguments, reason) -> names.contains(tool);
    }

    /**
     * Progress from anywhere inside this agent — including a delegated member running on another thread.
     * The workbench points this at its response stream so a team run is visible while it happens.
     */
    @FunctionalInterface
    public interface Progress {
        void event(java.util.Map<String, Object> payload);

        Progress NONE = payload -> { };
    }

    public LifeAgent progress(Progress sink) {
        this.progress = sink == null ? Progress.NONE : sink;
        return this;
    }

    public Progress progress() { return progress; }

    private static String abbreviate(String text, int limit) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    @Override
    public void close() throws IOException {
        // 先放自己创建的东西（后台线程、插件 jar 的句柄）——共享存储的智能体也有这些。
        if (scheduler != null) scheduler.close();
        if (extensions != null) extensions.close();   // 放掉插件 jar 的文件句柄
        if (masteryStore != null) {
            try {
                masteryStore.close();
            } catch (Exception ignored) {
                // 掌握度只是辅助表，关不上也要继续关数据库，不能拖住整体退出。
            }
        }
        // 库归它的创建者：子智能体、换角色的视图、以及复用调用方 owner 的智能体都不关它。
        if (!ownsRuntime) return;
        try {
            runtime.close();
        } catch (Exception failure) {
            throw new IOException("关闭数据目录失败", failure);
        }
    }
}
