package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.agent.ToolSpec;
import life.spf.model.ChatModel;
import life.spf.model.ToolCall;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.ObjectMapper;

/**
 * Bridges the browser and the agent loop.
 *
 * <p>The hard part is approval: an HTTP response stream cannot ask a question and also wait for the
 * answer. So when a CONFIRM-tier tool comes up, the loop emits an {@code approval} event on the open
 * stream and blocks that request's thread; the browser renders a card, the user clicks, and a separate
 * POST to {@code /api/approvals/{id}} releases the wait. A timeout is a refusal, never a silent yes.
 *
 * <p>Progress and tool activity ride the same stream as {@code step}/{@code tool} events so the user sees
 * what the agent is doing instead of a spinner.
 */
final class WorkbenchAgent implements AutoCloseable {
    /** Writes one NDJSON event to the open response. */
    @FunctionalInterface
    interface Emit {
        void event(Map<String, Object> payload) throws IOException;
    }

    private static final long APPROVAL_TIMEOUT_SECONDS = 300;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final System.Logger LOG = System.getLogger("life.spf.WorkbenchAgent");

    private final LifeAgent agent;
    private final Memory memory;
    private final String scope;
    private final Map<String, CompletableFuture<Boolean>> waiting = new ConcurrentHashMap<>();
    private final Map<String, LifeAgent> byRole = new ConcurrentHashMap<>();
    private final Map<String, AgentLoop.Steering> active = new ConcurrentHashMap<>();
    private final ThreadLocal<Emit> emitter = new ThreadLocal<>();
    /** 「完全放开」开关的决定在这里、按调用时读取——切换立刻生效，不用重启。 */
    private final life.spf.AccessMode access;
    /** 用来判断「是不是已经有同样步骤的工作流了」。 */
    private final Path projectPath;
    /** 每日巡检要单独问一次模型（不走工具循环），所以把它留下来。 */
    private final ChatModel model;

    WorkbenchAgent(Path data, Path project, ChatModel model, String defaultModel, LifeTwinRuntime runtime)
            throws Exception {
        this.access = new life.spf.AccessMode(data);
        this.projectPath = project;
        this.model = model;
        // 存储 owner 由工作台创建并传进来：对话、摘要、管理接口从此是同一条连接、同一把锁。
        // 原来这里会 LifeAgent.open 内部再 new 一个 runtime，于是两个 Memory、两条连接、零互斥（P-03）。
        this.agent = LifeAgent.open(runtime.database(), data, project, model, defaultModel,
            // 完全放开时直接放行；否则照旧弹卡片等用户点。硬红线在 Gate 内部更早判定，两种模式都拦。
            (tool, arguments, reason) -> access.full() || awaitApproval(tool, arguments, reason),
            life.spf.agent.AgentLoop.Config.defaults(), life.spf.Role.ASSISTANT);
        this.memory = agent.memory();
        this.scope = agent.scope();
        // 习惯挖掘在启动时就把表建好：放到请求线程里懒加载会因为共用同一条 H2 连接而失败，
        // 失败又被 catch 吞掉——那种「功能悄悄不工作」的坑今天已经踩过一次了。
        try {
            this.habitMiner = new life.spf.HabitMiner(runtime.database());
        } catch (Exception unavailable) {
            this.habitMiner = null;
            LOG.log(System.Logger.Level.WARNING,
                "习惯挖掘不可用（不影响对话）：" + unavailable.getClass().getSimpleName()
                    + " " + unavailable.getMessage());
        }
    }

    /** 当前是否完全放开。 */
    boolean fullAccess() { return access.full(); }
    boolean fullAccess(boolean full) throws Exception { return access.set(full); }

    /** 这个月初以来跑过几次巡检（给界面显示「上次/下次」用）。 */
    java.util.Optional<String> lastSweep() {
        try {
            for (var fact : memory.knowledge(scope)) {
                if (fact.subject().startsWith("daily/")) return java.util.Optional.of(fact.subject().substring(6));
            }
        } catch (Exception unreadable) {
            // 读不到就当没跑过
        }
        return java.util.Optional.empty();
    }

    /**
     * 每日巡检：过一遍待办 → 能做的做掉 → 做不了的列成「等你确认」→ 写简报、写经验、提工作流。
     *
     * <p>无人值守时不会替用户点同意：需要确认的动作一律**不执行**，只排队等他自己看。
     * 「假装批准」比不做更糟——它会以为什么都办好了。
     */
    synchronized DailyBrief.Brief dailySweep(String modelId) throws Exception {
        String today = DailyBrief.today();
        if (lastSweep().filter(today::equals).isPresent()) {
            return new DailyBrief.Brief(today, java.util.List.of(), java.util.List.of(),
                java.util.List.of(), java.util.List.of(), "今天已经巡检过了。");
        }
        var todos = memory.commitments(scope).stream()
            .filter(fact -> !fact.kind().equals("commitment-done") && !fact.kind().equals("commitment-dropped"))
            .toList();

        var plans = java.util.List.<DailyBrief.Planned>of();
        if (!todos.isEmpty()) {
            String reply;
            try {
                // 这里只做「读清单、给判断」，不需要工具，所以直接问一次模型而不是跑整个循环。
                reply = model.chat(modelId, java.util.List.of(life.spf.model.ChatMessage.user(
                        "下面是用户的待办清单。逐条判断：这条现在能不能由你自己做完（只读检索、整理信息、起草文本、"
                            + "写本地文件都算能做），还是必须由用户决定，或者现在先不该动。"
                            + "对外发消息（QQ 等）一律归到「要用户确认」，不要当成自己能做。"
                            + "只输出 JSON 数组，每项 {\"id\":\"原样照抄的 id\",\"decision\":\"do|ask|skip\",\"reason\":\"一句话\"}。"
                            + "不要输出别的文字。\n\n" + DailyBrief.render(todos))),
                    java.util.List.of()).text();
            } catch (Exception unavailable) {
                reply = "";
            }
            plans = DailyBrief.parse(reply, todos);
        }

        var done = new java.util.ArrayList<DailyBrief.Outcome>();
        var waiting = new java.util.ArrayList<String>();
        for (var plan : plans) {
            if (!plan.decision().equals("do")) {
                if (plan.decision().equals("ask")) waiting.add(plan.title() + "（" + plan.reason() + "）");
                continue;
            }
            try {
                // 无人值守：需要确认的工具会被拒绝并记下来，而不是卡住等一个不存在的人。
                var outcome = agent.ask("daily-" + today, modelId,
                    "这是每日巡检。请只处理这一条待办，能做完就做完并用两三句话说明结果，做不了就说清卡在哪：\n"
                        + plan.title() + "\n（不要顺便处理别的待办，也不要对外发消息。）");
                boolean ok = !outcome.exhausted();
                done.add(new DailyBrief.Outcome(plan.title(), ok, outcome.text()));
                if (!ok) waiting.add(plan.title() + "（步数用完，没做完）");
            } catch (Exception failure) {
                done.add(new DailyBrief.Outcome(plan.title(), false,
                    failure.getClass().getSimpleName() + " " + DailyBrief.oneLine(failure.getMessage(), 80)));
            }
        }

        var habits = new java.util.ArrayList<String>();
        if (habitMiner != null) {
            try {
                for (var habit : habitMiner.pending(scope)) {
                    habits.add(habit.readable() + "（已做 " + habit.hits() + " 次）");
                }
            } catch (Exception unreadable) {
                // 提不出建议不影响巡检
            }
        }

        String text = DailyBrief.compose(today, plans, done, waiting, habits);
        // 写成对话里的一条消息：用户打开工作台就能看到，不用去别处找。
        memory.appendAgentMessages(scope, "@workbench",
            java.util.List.of(life.spf.model.ChatMessage.assistant(text, null)));
        // 记忆里只留结论，别把整篇简报塞进每一轮的提示词。
        int version = memory.latest(scope, "daily/" + today).map(Memory.Fact::version).orElse(0);
        memory.append(scope, "daily/" + today, version,
            DailyBrief.summary(today, plans, done, waiting), "daily-sweep", "document");
        if (!done.isEmpty()) {
            int experience = memory.latest(scope, "experience/daily-" + today).map(Memory.Fact::version).orElse(0);
            memory.append(scope, "experience/daily-" + today, experience,
                "巡检经验：" + String.join("；", done.stream()
                    .map(item -> item.title() + (item.ok() ? " → 做完了" : " → 卡住了")).toList()),
                "daily-sweep", "reported-experience");
        }
        return new DailyBrief.Brief(today, plans, done, waiting, habits, text);
    }

    Memory memory() { return memory; }

    /** 渠道插件：Workbench 用它们做兜底路由。 */
    java.util.List<life.spf.ext.Extension> extensions() { return agent.extensions(); }

    String scope() { return scope; }

    LifeAgent delegate() { return agent; }

    /** One chat turn. Returns the answer plus the model id, matching the legacy reply shape. */
    AssistantService.Reply reply(String modelId, String question, String session, String roleId, Emit events)
            throws Exception {
        return reply(modelId, question, session, roleId, java.util.List.of(), events);
    }

    /** 同一轮，但用户消息可以带图片：截图直接给模型看，不用先落成文件再读。 */
    AssistantService.Reply reply(String modelId, String question, String session, String roleId,
                                 java.util.List<life.spf.model.ChatMessage.Image> images, Emit events)
            throws Exception {
        var scoped = agentFor(roleId);
        var loop = scoped.loop();
        var steering = new AgentLoop.Steering();
        if (active.putIfAbsent(session, steering) != null)
            throw new IllegalStateException("请稍候，上一条消息仍在处理中。");
        loop.listener(new AgentLoop.Listener() {
            @Override
            public void onStep(int step, int maxSteps) {
                emitQuietly(events, events == null ? null : Map.of("step", step, "steps", maxSteps));
            }

            @Override
            public void onPhaseProgress(String id, List<ToolCall> calls, String status) {
                if (events == null) return;
                var labels = calls.stream().map(call -> actionLabel(call.name())).distinct().toList();
                String label = String.join("、", labels.subList(0, Math.min(3, labels.size())));
                if (labels.size() > 3) label += "等";
                emitQuietly(events, Map.of("phaseProgress", Map.of(
                    "id", id, "label", label, "status", status)));
            }

            @Override
            public void onToolProgress(String phaseId, String id, ToolCall call, String status) {
                if (events == null) return;
                String name = call.name().matches("[A-Za-z0-9_-]{1,80}") ? call.name() : "unknown";
                emitQuietly(events, Map.of("toolProgress", Map.of(
                    "phaseId", phaseId, "id", id, "name", name, "status", status,
                    "action", actionLabel(name), "target", actionTarget(name, call.arguments()))));
            }

            @Override
            public void onSteering(List<AgentLoop.Steering.Message> messages) {
                emitQuietly(events, Map.of("steering", messages));
            }

            @Override
            public void onReplySuperseded() {
                emitQuietly(events, Map.of("resetDelta", true));
            }

            @Override
            public void onToolCall(ToolCall call, ToolSpec.Risk risk, String result) {
                if (events == null) return;
                emitQuietly(events, Map.of("tool", Map.of(
                    "name", call.name(),
                    "risk", risk.name(),
                    "result", abbreviate(result, 500))));
            }

            @Override
            public void onToolBatch(int count) {
                if (events == null) return;
                // 一批只读工具正在并发跑，界面可以据此显示进度而不是干等
                emitQuietly(events, Map.of("toolBatch", count));
            }

            @Override
            public void onMastered(ToolCall call, String reason) {
                if (events == null) return;
                // 本该确认的调用这次没问：必须让用户看见，否则"少问一次"就是静默行为
                emitQuietly(events, Map.of("mastered", Map.of(
                    "name", call.name(),
                    "reason", reason)));
            }

            @Override
            public void onCompacted(int before, int after) {
                if (events == null) return;
                // 压缩是有损的：早期内容变成了检查点。不告诉用户，长对话里模型「突然忘了」就成了玄学。
                emitQuietly(events, Map.of("compacted", Map.of(
                    "before", before,
                    "after", after,
                    "saved", Math.max(0, before - after))));
            }

            @Override
            public void onBlocked(ToolCall call, String reason, String kind) {
                if (events == null) return;
                // 被拦下不等于「它做不到」。把原因和能做的选择一起交给界面，
                // 用户看到的才不是两个红字「失败」。
                emitQuietly(events, Map.of("blocked", Map.of(
                    "tool", call.name(),
                    "reason", reason == null ? "" : reason,
                    "kind", kind == null ? "" : kind)));
            }
        });
        emitter.set(events);
        try {
            // 学习飞轮：把这一轮里明确的偏好/纠正沉淀成长期记忆。
            // 换到 AgentLoop 之后这里一度漏掉了，导致「记住…」在新路径上完全失效。
            try {
                new LearningLoop(memory).observe(scope, question, "workbench");
            } catch (Exception learnSkip) {
                // 记忆沉淀失败不能挡住正常回答。
            }
            // Point progress at this response stream so delegated members report while they run.
            LifeAgent.Progress sink = events == null ? LifeAgent.Progress.NONE
                : payload -> emitQuietly(events, payload);
            agent.progress(sink);
            scoped.progress(sink);
            var outcome = loop.run(session, modelId, question, images, steering);
            // 图确实送到了服务端，但有些模型/网关不收图片，会回一句「Unsupported Image」。
            // 这不是我们的管道问题，可用户看到的是"它说看不到图"，所以要说清楚原因和下一条路。
            if (images != null && !images.isEmpty() && looksLikeImageRefusal(outcome.text())) {
                emitQuietly(events, Map.of("imageUnsupported", true));
            }
            offerHabit(outcome, events);
            return new AssistantService.Reply(outcome.text(), modelId);
        } finally {
            steering.close();
            active.remove(session, steering);
            agent.progress(null);
            scoped.progress(null);
            emitter.remove();
        }
    }

    /**
     * 这一轮用过的工具序列攒够次数后，提议把它固化成工作流。
     *
     * <p>只提议、不自动加装：写 {@code workflows/} 得用户点头。已经存在同样步骤的工作流也不再提。
     */
    private void offerHabit(life.spf.agent.AgentLoop.Outcome outcome, Emit events) {
        if (outcome == null || events == null || habitMiner == null) return;
        // 只数「这一轮」的工具调用：outcome.messages() 里还带着之前各轮的历史，
        // 全算进来签名就变成一长串混着旧调用的东西，永远配不上——第一次实现就是这么错的。
        var names = new java.util.ArrayList<String>();
        for (int i = outcome.messages().size() - 1; i >= 0; i--) {
            var message = outcome.messages().get(i);
            if (message.role() == life.spf.model.ChatMessage.Role.USER) break;
            for (var call : message.toolCalls()) names.add(call.name());
        }
        java.util.Collections.reverse(names);
        try {
            var due = habitMiner.record(scope, names);
            if (due.isEmpty()) return;
            var habit = due.get();
            if (alreadyWorkflow(habit.tools())) return;
            emitQuietly(events, Map.of("habit", Map.of(
                "signature", habit.signature(),
                "tools", habit.tools(),
                "readable", habit.readable(),
                "hits", habit.hits())));
        } catch (Exception unavailable) {
            if (warnedHabitFailure.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING,
                    "习惯挖掘记录失败（不影响对话，后续同类不再重复报）："
                        + unavailable.getClass().getSimpleName() + " " + unavailable.getMessage());
            }
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean warnedHabitFailure =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** 已经有同样步骤的工作流了吗——有就别再劝了。 */
    private boolean alreadyWorkflow(java.util.List<String> tools) {
        try {
            for (var spec : life.spf.WorkflowLibrary.catalog(projectPath)) {
                if (spec.steps().equals(tools)) return true;
            }
        } catch (Exception unreadable) {
            // 读不到就当没有，宁可多提一次。
        }
        return false;
    }

    private life.spf.HabitMiner habitMiner;

    private life.spf.HabitMiner habits() throws Exception {
        // 用存储 owner 那一条连接（同一个对象就是锁，见 Store）。
        if (habitMiner == null) habitMiner = new life.spf.HabitMiner(memory.store());
        return habitMiner;
    }

    AssistantService.Reply reply(String modelId, String question, String session, Emit events)
            throws Exception {
        return reply(modelId, question, session, null, events);
    }

    String steer(String session, String message) {
        var steering = active.get(session);
        if (steering == null) return null;
        var id = UUID.randomUUID().toString();
        return steering.enqueue(new AgentLoop.Steering.Message(id, message)) ? id : null;
    }

    /** The roles the user can pick from, with the tool surface each one implies. */
    java.util.List<Map<String, Object>> roles() throws Exception {
        var out = new java.util.ArrayList<Map<String, Object>>();
        for (var role : agent.roleStore().all()) {
            out.add(Map.of(
                "id", role.id(),
                "name", role.name(),
                "persona", abbreviate(role.persona(), 160),
                "tools", role.tools().isEmpty() ? java.util.List.of("*") : role.tools(),
                "canDelegate", role.canDelegate(),
                "maxSteps", role.maxSteps()));
        }
        return out;
    }

    /** Reuses one agent per role: same runtime and memory, different tool set and persona. */
    private LifeAgent agentFor(String roleId) throws Exception {
        if (roleId == null || roleId.isBlank() || roleId.equals(agent.role().id())) return agent;
        var cached = byRole.get(roleId);
        if (cached != null) return cached;
        var role = agent.roleStore().get(roleId)
            .orElseThrow(() -> new IllegalArgumentException("没有这个角色：" + roleId));
        var scoped = agent.withRole(role);
        byRole.put(roleId, scoped);
        return scoped;
    }

    /** Called by the HTTP layer when the user answers an approval card. */
    boolean resolve(String id, boolean approved) {
        var future = waiting.get(id);
        if (future == null) return false;
        return future.complete(approved);
    }

    /** True when at least one approval is parked, so the UI can show a hint on reconnect. */
    boolean hasPendingApprovals() { return !waiting.isEmpty(); }

    /**
     * How full this conversation is, as a percentage of the model window.
     *
     * <p>The loop compacts automatically, but compaction is lossy: the user should be told when a
     * conversation is long enough that starting a new one would give better answers.
     */
    int contextPercent(String session) {
        try {
            var history = memory.agentMessages(scope, session, 400);
            if (history.isEmpty()) return 0;
            int used = life.spf.LifeContext.estimateTokens(history);
            int window = life.spf.LifeContext.windowFromEnvironment();
            return Math.min(100, (int) Math.round(used * 100.0 / Math.max(1, window)));
        } catch (Exception unavailable) {
            return 0;
        }
    }

    private boolean awaitApproval(String tool, String arguments, String reason) {
        var events = emitter.get();
        String id = UUID.randomUUID().toString();
        var future = new CompletableFuture<Boolean>();
        waiting.put(id, future);
        try {
            if (events != null) {
                emitQuietly(events, Map.of("approval", Map.of(
                    "id", id,
                    "tool", tool,
                    "reason", reason,
                    "arguments", abbreviate(arguments, 1_500))));
            }
            // 分段等待并顺手探一下连接：用户关掉页面之后，这张审批卡就永远不会有人点了。
            // 一次等满 300 秒的后果是——对话锁被占着，新消息只会收到「请稍候，上一条消息仍在处理中」，
            // 而且界面上连卡片都没有，用户等五分钟也没法自己解开。断开就按拒绝处理。
            while (true) {
                try {
                    return future.get(2, TimeUnit.SECONDS);
                } catch (TimeoutException tick) {
                    if (events == null) continue;
                    // 页面已关就没人会点这张卡片了：立刻当拒绝，别让对话锁挂满五分钟。
                    if (!stillConnected(events)) return false;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception unavailable) {
            return false;
        } finally {
            waiting.remove(id);
            if (events != null) emitQuietly(events, Map.of("approvalDone", id));
        }
    }

    /** 往流里写一个前端会忽略的 ping，写不进去就说明这一轮已经没有人在看了。 */
    private static boolean stillConnected(Emit events) {
        try {
            synchronized (events) {
                events.event(Map.of("ping", true));
            }
            return true;
        } catch (Exception gone) {
            return false;
        }
    }

    private static void emitQuietly(Emit emit, Map<String, Object> payload) {
        if (emit == null || payload == null) return;
        try {
            synchronized (emit) {
                emit.event(payload);
            }
        } catch (IOException disconnected) {
            // The browser went away; the loop keeps its own durable state and will be re-read on reload.
        }
    }

    /** 模型或网关明确表示读不了图。措辞各家常不一样，这里只认几种最常见的。 */
    static boolean looksLikeImageRefusal(String answer) {
        if (answer == null || answer.isBlank()) return false;
        String text = answer.toLowerCase(Locale.ROOT);
        if (text.contains("unsupported image")
            || text.contains("无法读取图片")
            || text.contains("看不到这张图")
            || text.contains("无法查看图片")
            || text.contains("image not supported")) return true;
        // 「cannot/can't process images」这种英文说法要看两个词同时出现，
        // 否则会把 "I cannot open the file" 这类无关句子也算进来
        boolean englishSubject = text.contains("image") || text.contains("picture");
        boolean englishRefusal = text.contains("cannot") || text.contains("can't")
            || text.contains("unable to") || text.contains("not able to")
            || text.contains("not support");
        return englishSubject && englishRefusal;
    }

    private static String abbreviate(String text, int limit) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    private static String actionLabel(String name) {
        return switch (name) {
            case "read_file" -> "读取文件";
            case "read_image" -> "查看图片";
            case "list_dir" -> "查看目录";
            case "write_file" -> "写入文件";
            case "edit_file" -> "编辑文件";
            case "delete_file" -> "删除文件";
            case "locate" -> "搜索代码";
            case "symbol" -> "查找符号";
            case "run_command" -> "运行命令";
            case "web_search" -> "搜索网页";
            case "web_fetch" -> "读取网页";
            case "download" -> "下载文件";
            case "github_search" -> "搜索 GitHub";
            case "github_repo" -> "查看 GitHub 仓库";
            case "github_file" -> "读取 GitHub 文件";
            case "github_issues" -> "查看 GitHub 议题";
            case "delegate" -> "委派任务";
            case "team_run" -> "运行协作任务";
            case "agent_list" -> "查看智能体";
            case "agent_manage" -> "管理智能体";
            case "schedule_list" -> "查看计划任务";
            case "schedule_manage" -> "管理计划任务";
            case "workflow_list" -> "查看工作流";
            case "workflow_run" -> "运行工作流";
            case "self_rules" -> "查看规则";
            case "self_edit" -> "更新规则";
            default -> "调用工具";
        };
    }

    private static String actionTarget(String name, String arguments) {
        String field = switch (name) {
            case "list_dir", "read_file", "read_image", "write_file", "edit_file", "delete_file",
                 "github_file", "download" -> "path";
            case "github_repo", "github_issues" -> "repo";
            case "web_fetch" -> "url";
            case "web_search", "github_search" -> "query";
            case "symbol", "workflow_run" -> "name";
            case "delegate" -> "role";
            case "agent_manage", "schedule_manage" -> "id";
            default -> "";
        };
        if (field.isEmpty()) return "";
        try {
            var node = JSON.readTree(arguments);
            var value = node == null ? null : node.path(field);
            if (value == null || !value.isString()) return "";
            String target = value.asString();
            if (field.equals("url")) target = URI.create(target).getHost();
            return target == null ? "" : abbreviate(target.replaceAll("[\\p{Cc}\\p{Cf}]", " "), 120);
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    @Override
    public void close() throws IOException {
        agent.close();
    }
}
