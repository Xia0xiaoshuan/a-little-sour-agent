package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolSpec;
import life.spf.ext.ExtensionContext;
import life.spf.ext.Facts;
import life.spf.ext.Guard;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 本体给插件的运行时上下文实现。
 *
 * <p>放在 {@code life.spf} 包里是刻意的：只有这个包能碰 {@link Memory} 这类内部类型，
 * 而插件只能看到 {@link ExtensionContext} 这个窄接口。**能力边界靠包可见性实现，
 * 不靠文档里的「请不要」**——这是整个项目一贯的做法。
 */
final class CoreExtensionContext implements ExtensionContext {
    /** 让本体的模型替插件写一段文字；没有模型的进程（例如纯命令行）传 null。 */
    @FunctionalInterface
    interface Composer {
        String compose(String modelId, String input, String instruction) throws Exception;
    }

    private final String namespace;
    private final Path data;
    private final Path project;
    private final String scope;
    private final Memory memory;
    private final life.spf.agent.ToolRegistry registry;
    private final Composer composer;
    /** 内核风险门的单向视图：插件只能问「否决吗」，判不了、也撤不了。 */
    private final Guard guard;

    CoreExtensionContext(String namespace, Path data, Path project, String scope,
                         Memory memory, life.spf.agent.ToolRegistry registry, Composer composer) {
        this(namespace, data, project, scope, memory, registry, composer, null);
    }

    /**
     * 同上，外加内核风险门。
     *
     * <p>给 {@code gate} 传 null 等于「这个进程没有风险门」，插件拿到的 {@link Guard} 永不否决——
     * 这是命令行与用例的现状，不是推荐配置。内核自己的装配点（{@code LifeAgent}、{@code LifeTwin}）都会传。
     */
    CoreExtensionContext(String namespace, Path data, Path project, String scope,
                         Memory memory, life.spf.agent.ToolRegistry registry, Composer composer,
                         Gate gate) {
        this.namespace = namespace;
        this.data = data;
        this.project = project;
        this.scope = scope;
        this.memory = memory;
        this.registry = registry;
        this.composer = composer;
        this.guard = guardOf(gate, registry);
    }

    /**
     * 把内核的 {@link Gate} 压成单向端口。
     *
     * <p>只把 {@code DENY} 交出去，{@code ASK} 不在这里变成否决：插件自己的确认状态机
     * （{@code ActionLoop} 的 confirm/掌握度、界面上的「确认发送」）就是它那一次点头，
     * 而「这条线绝不能越过」的是硬红线与永久禁止——那才是插件不能自证的判断。
     *
     * <p>风险档优先取内核工具表里的声明（同一个工具在本体怎么声明就怎么判）；
     * 表里没有这个工具时按 CONFIRM 造一张，只为让硬红线有工具名可匹配，风险档不参与否决。
     */
    private static Guard guardOf(Gate gate, life.spf.agent.ToolRegistry registry) {
        if (gate == null) return Guard.NONE;
        return (tool, arguments) -> {
            var declared = registry == null ? null : registry.find(tool).orElse(null);
            var spec = declared != null ? declared
                : ToolSpec.of(tool).risk(ToolSpec.Risk.CONFIRM).handler(ignored -> "").build();
            var decision = gate.decide(spec, arguments);
            return decision.verdict() == Gate.Verdict.DENY ? decision.reason() : null;
        };
    }

    @Override public String namespace() { return namespace; }
    @Override public Path dataDirectory() { return data.resolve(namespace); }
    @Override public Path project() { return project; }
    @Override public String scope() { return scope; }
    @Override public Facts facts() { return new MemoryFacts(); }

    private volatile life.spf.ext.Inbox inbox;

    @Override public life.spf.ext.Inbox inbox() {
        var ready = inbox;
        if (ready != null) return ready;
        synchronized (this) {
            // 并发下只建一个：AUTO 级工具是整批并发调用的，懒加载不加锁会建出两个收件箱。
            if (inbox == null) inbox = new life.spf.CoreInbox(memory.store());
            return inbox;
        }
    }

    /**
     * 共享存储 owner（插件写自己那几张表用）。
     *
     * <p>插件原来自己 {@code DriverManager.getConnection} 开到同一个 H2 文件上——那是同一个库的
     * 第二个 owner，两边互不知道对方的锁。现在拿到的就是本体这一个：要动库先
     * {@code synchronized (store)}，锁和资源同一个对象。
     */
    @Override public life.spf.ext.Store database() { return memory.store(); }

    @Override public life.spf.agent.ToolRegistry registry() { return registry; }

    @Override public Guard guard() { return guard; }

    @Override public String personaVoice() {
        try {
            return Persona.voice(memory, scope);
        } catch (Exception unavailable) {
            // 人设读不出来不该让渠道开不了口：空串等于「没有额外风格」。
            log(System.Logger.Level.WARNING, "人设读取失败，插件按默认措辞工作：" + unavailable);
            return "";
        }
    }

    @Override public List<Turn> transcript(String session, int budgetChars) {
        if (session == null || session.isBlank() || budgetChars <= 0) return List.of();
        try {
            var turns = memory.messages(scope, session);
            var out = new ArrayList<Turn>();
            int used = 0;
            for (var turn : turns) {
                String line = turn.content();
                if (line == null) continue;
                if (used + line.length() > budgetChars) break;
                out.add(new Turn(turn.role(), line));
                used += line.length();
            }
            return out;
        } catch (Exception unavailable) {
            log(System.Logger.Level.WARNING, "会话历史读取失败，草稿上下文只带事实：" + unavailable);
            return List.of();
        }
    }

    @Override public String compose(String modelId, String input, String instruction) throws Exception {
        if (composer == null) throw new UnsupportedOperationException("当前进程没有可用模型（命令行模式下请改用工作台）");
        return composer.compose(modelId, input, instruction);
    }

    @Override public void log(System.Logger.Level level, String message) {
        System.getLogger("life.spf.ext." + namespace).log(level, message);
    }

    /** 将插件的查询限定在当前项目的记忆作用域。 */
    private final class MemoryFacts implements Facts {
        @Override public int remember(String subject, String body, String kind, String origin) throws Exception {
            int version = memory.latest(scope, subject).map(Memory.Fact::version).orElse(0);
            memory.append(scope, subject, version, body,
                origin == null || origin.isBlank() ? "ext:" + namespace : origin,
                kind == null || kind.isBlank() ? "ext" : kind);
            return version + 1;
        }

        @Override public List<String> recall(String prefix) throws Exception {
            var out = new ArrayList<String>();
            for (var fact : memory.current(scope)) {
                if (prefix != null && !prefix.isBlank() && !fact.subject().startsWith(prefix)) continue;
                out.add(fact.subject() + ": " + fact.body());
            }
            return out;
        }

        @Override public List<Entry> recallEntries(String prefix) throws Exception {
            return memory.current(scope).stream()
                .filter(fact -> fact.subject().startsWith(prefix))
                .map(fact -> new Entry(fact.subject(), fact.body(), fact.kind(), fact.origin()))
                .toList();
        }

        @Override public java.util.Optional<String> latest(String subject) throws Exception {
            return memory.latest(scope, subject).map(Memory.Fact::body);
        }
    }
}
