package life.spf.plugins.qq;

import life.spf.agent.ToolRegistry;
import life.spf.ext.ExtensionContext;
import life.spf.ext.Inbox;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 测试用的内核上下文：只实现插件真正会用到的那几样——记忆、作用域、人设措辞、本会话历史、
 * 模型（{@link #compose}）、工具注册表与日志。
 *
 * <p>收件箱在纯判定用例里用不到，真要用就走集成测试（{@link QQExtensionIT}），
 * 这里宁可抛异常，也不要假装它能用。
 *
 * <p>注册表与日志改成「有状态」是第 4 步加的：路由与 {@code start(...)} 都要往注册表里放工具，
 * 也要把「没有模型」这类提示记下来，原来的每次新建一个空表、日志直接丢掉，这两件事就都验不了。
 */
final class TestContext implements ExtensionContext {

    /** 一次「让模型写一段」的完整输入，用例据此确认起草带了哪些材料、要求是否逐字正确。 */
    record Composed(String model, String input, String instruction) { }

    /** 记下来的日志，用来验证「只提示一次」这类行为。 */
    record Logged(System.Logger.Level level, String message) { }

    private final Path data;
    private final Path project;
    private final String scope;
    private final TestFacts facts = new TestFacts();
    private final ToolRegistry registry = new ToolRegistry();
    private final Map<String, List<Turn>> sessions = new LinkedHashMap<>();
    private final List<Composed> composed = new ArrayList<>();
    private final List<Logged> logs = new ArrayList<>();
    private Function<String, String> composer;
    private String voice = "";
    /** 共享存储 owner：只有在真的需要写插件自己那几张表的用例里才有；纯判定用例保持为 null。 */
    private life.spf.ext.Store store;
    /** 内核风险门的单向端口：默认「没有门」，要验「内核否决之后一个字都不发」的用例才塞一个进来。 */
    private life.spf.ext.Guard guard = life.spf.ext.Guard.NONE;
    /** 收件端口：学习回路那几条用例要真收件，就由用例塞一个假的进来（端口语义和内核一致）。 */
    private Inbox inbox;

    TestContext(Path data, Path project) {
        this(data, project, "scope-" + project.getFileName());
    }

    TestContext(Path data, Path project, String scope) {
        this.data = data;
        this.project = project;
        this.scope = scope;
    }

    /** 接上真实的存储 owner（由用例创建并负责关闭，和内核里一样）。 */
    TestContext database(life.spf.ext.Store store) {
        this.store = store;
        return this;
    }

    /** 设成人设措辞，用来验证「起草时带上主人的表达风格」。 */
    TestContext voice(String personaVoice) {
        this.voice = personaVoice;
        return this;
    }

    /** 让 {@link #compose} 用这个函数作答（入参是给模型的原始材料）；没设过就当成「这个进程没有模型」。 */
    TestContext composer(Function<String, String> answer) {
        this.composer = answer;
        return this;
    }

    /** 往某个会话里追加一轮历史，用来验证「只读本会话」。 */
    TestContext turn(String session, String role, String content) {
        sessions.computeIfAbsent(session, key -> new ArrayList<>()).add(new Turn(role, content));
        return this;
    }

    List<Composed> composed() { return composed; }

    List<Logged> logs() { return logs; }

    List<String> loggedMessages() { return logs.stream().map(Logged::message).toList(); }

    @Override public String namespace() { return "qq"; }

    @Override public Path dataDirectory() { return data; }

    @Override public Path project() { return project; }

    @Override public String scope() { return scope; }

    @Override public TestFacts facts() { return facts; }

    @Override public Inbox inbox() {
        if (inbox == null) throw new UnsupportedOperationException("纯判定用例不碰收件箱；需要真收件请用集成测试");
        return inbox;
    }

    /** 接上一个收件端口（端口语义与内核一致：同一个外部编号只收一次）。 */
    TestContext inbox(Inbox port) {
        this.inbox = port;
        return this;
    }

    @Override public life.spf.ext.Store database() {
        if (store == null) throw new UnsupportedOperationException("这个用例没有接存储 owner");
        return store;
    }

    @Override public ToolRegistry registry() { return registry; }

    /** 接上内核交出来的风险门（生产里是 {@code CoreExtensionContext#guard()}）。 */
    TestContext guard(life.spf.ext.Guard port) {
        this.guard = port == null ? life.spf.ext.Guard.NONE : port;
        return this;
    }

    @Override public life.spf.ext.Guard guard() { return guard; }

    @Override public String personaVoice() { return voice; }

    @Override public List<Turn> transcript(String session, int budgetChars) {
        var turns = sessions.getOrDefault(session, List.of());
        var out = new ArrayList<Turn>();
        int used = 0;
        for (var turn : turns) {
            if (used + turn.content().length() > budgetChars) break;
            out.add(turn);
            used += turn.content().length();
        }
        return out;
    }

    @Override public String compose(String modelId, String input, String instruction) {
        if (composer == null)
            throw new UnsupportedOperationException("当前进程没有可用模型（命令行模式下请改用工作台）");
        composed.add(new Composed(modelId, input, instruction));
        return composer.apply(input);
    }

    @Override public void log(System.Logger.Level level, String message) {
        logs.add(new Logged(level, message));
    }
}
