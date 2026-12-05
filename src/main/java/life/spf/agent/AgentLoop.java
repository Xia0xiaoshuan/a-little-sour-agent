package life.spf.agent;

import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.ToolCall;
import life.spf.model.ToolSchema;
import life.spf.model.Usage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The agent turn loop: model → tools → model, until it answers or runs out of budget.
 *
 * <p>Invariants that make this safe to hand a real filesystem and a real shell:
 * <ul>
 *   <li><b>Every tool call gets a matching tool result.</b> An unknown tool, a refusal, or an exception
 *       becomes a result message; the loop never silently drops a call, because a provider will reject a
 *       transcript where a call has no answer.</li>
 *   <li><b>Persist before executing.</b> The assistant's tool-call message is appended to the transcript
 *       before the tools run, so a crash cannot lose the record of what was attempted.</li>
 *   <li><b>Tool output is data.</b> Results are truncated and spilled to disk; nothing in them is ever
 *       re-interpreted as an instruction by the loop itself.</li>
 *   <li><b>Budget exhaustion is summarised, not truncated.</b> Hitting the step cap triggers one final
 *       toolless request asking for what was done and what remains.</li>
 * </ul>
 */
public final class AgentLoop {
    /** Loop limits. {@code historyMessages} bounds how much prior conversation is replayed. */
    public record Config(int maxSteps, int historyMessages, int maxToolResultChars) {
        public Config {
            if (maxSteps < 1) throw new IllegalArgumentException("maxSteps 至少为 1");
            if (historyMessages < 0) throw new IllegalArgumentException("historyMessages 不能为负");
            if (maxToolResultChars < 500) throw new IllegalArgumentException("工具结果上限过小");
        }

        public static Config defaults() { return new Config(40, 40, 24_000); }
    }

    /** Progress callbacks for a UI. Streaming text arrives separately via {@code ModelOutput}. */
    public interface Listener {
        default void onStep(int step, int maxSteps) { }
        default void onToolCall(ToolCall call, ToolSpec.Risk risk, String result) { }
        default void onPhaseProgress(String id, List<ToolCall> calls, String status) { }
        /** Running and terminal events can arrive from concurrent tool workers. */
        default void onToolProgress(String phaseId, String id, ToolCall call, String status) { }

        /**
         * 一批工具调用正在并发执行。只在整批都是「AUTO 风险且未命中硬红线」时触发，
         * 也就是说这批判定过的情况下没有人会在回路里。
         */
        default void onToolBatch(int count) { }

        /**
         * 一次本该向人确认的调用，因为掌握度直接放行了。
         *
         * <p>这条事件必须存在：用户有权知道自己批准过的东西现在不再问了。
         * 没有它，「少问了一次」就会变成静默行为。
         */
        default void onMastered(ToolCall call, String reason) { }

        /**
         * 上下文刚被压缩过：{@code before} → {@code after} 是压缩前后的 token 估算。
         *
         * <p>这条事件必须存在，理由和 {@link #onMastered} 一样：压缩是**有损**的，用户有权知道
         * 哪些早期内容已经不在模型眼前了。没有它，长对话里模型突然忘了前面的约定会显得毫无缘由。
         */
        default void onCompacted(int before, int after) { }

        /**
         * 一次调用被拦下了，而且用户可能想干预：被硬红线拒绝、被人工否掉、工具不存在、被本体只读或角色白名单挡住。
         *
         * <p>为什么要有这条：这些失败原来只出现在工具结果里，用户看到的是「写入文件 失败」两个红字，
         * 既不知道原因也不知道能做什么。上报之后界面可以给出具体选择（换个做法 / 加装能力 / 去配置）。
         *
         * @param kind {@code denied} 硬红线 · {@code refused} 人工拒绝 · {@code unknown} 工具不存在
         *             · {@code blocked} 权限或边界挡住
         */
        default void onBlocked(ToolCall call, String reason, String kind) { }

        default void onFinal(String text, int steps, boolean exhausted) { }
        default void onSteering(List<Steering.Message> messages) { }
        default void onReplySuperseded() { }

        Listener NONE = new Listener() { };
    }

    public record Outcome(String text, int steps, boolean exhausted, List<ChatMessage> messages) { }

    private record Invocation(String phaseId, String id, ToolCall call, AtomicReference<ToolResult> result) { }

    /** Input from the user for one running turn. Finalization and enqueue share the same lock. */
    public static final class Steering {
        public record Message(String id, String message) { }

        private final List<Message> pending = new ArrayList<>();
        private boolean closed;

        public synchronized boolean enqueue(Message message) {
            if (closed) return false;
            pending.add(message);
            return true;
        }

        public synchronized void close() {
            closed = true;
        }

        private synchronized List<Message> drain() {
            var messages = List.copyOf(pending);
            pending.clear();
            return messages;
        }

        private synchronized boolean acceptReply(boolean finalAnswer) {
            if (!pending.isEmpty()) return false;
            if (finalAnswer) closed = true;
            return true;
        }
    }

    private final ChatModel model;
    private final ToolRegistry tools;
    private final Gate gate;
    private final Transcript transcript;
    private final ContextEngine context;
    private final Config config;
    private final Path spillDirectory;
    private Listener listener = Listener.NONE;
    private boolean parallelTools = true;

    public AgentLoop(ChatModel model, ToolRegistry tools, Gate gate, Transcript transcript,
                     ContextEngine context, Config config, Path spillDirectory) throws IOException {
        this.model = Objects.requireNonNull(model, "需要一个模型");
        this.tools = Objects.requireNonNull(tools, "需要一个工具注册表");
        this.gate = Objects.requireNonNull(gate, "需要一个风险门");
        this.transcript = Objects.requireNonNull(transcript, "需要一份记录");
        this.context = Objects.requireNonNull(context, "需要一个上下文引擎");
        this.config = config == null ? Config.defaults() : config;
        this.spillDirectory = spillDirectory;
        if (spillDirectory != null) Files.createDirectories(spillDirectory);
    }

    public AgentLoop listener(Listener value) {
        this.listener = value == null ? Listener.NONE : value;
        return this;
    }

    /**
     * 是否允许把一批只读工具调用并发执行。默认开启。
     *
     * <p>并发条件刻意收得很紧：整批调用都必须是 AUTO 风险、并且都没命中硬红线。
     * 只要有一个调用需要向人确认，整批就退回串行——因为确认卡片只能一条一条问，
     * 而且把「等人批准」和「已经在跑」混在一起会让审计记录难以阅读。
     */
    public AgentLoop parallelTools(boolean value) {
        this.parallelTools = value;
        return this;
    }

    public Config config() { return config; }

    public Outcome run(String session, String modelId, String userText) throws Exception {
        return run(session, modelId, userText, List.of(), new Steering());
    }

    public Outcome run(String session, String modelId, String userText, Steering steering) throws Exception {
        return run(session, modelId, userText, List.of(), steering);
    }

    /**
     * 一轮对话，本轮用户消息可以附带图片。
     *
     * <p>图片只进这一轮的请求，不进长期轨迹：{@link Transcript} 存的是文本，
     * 一张截图几百 KB，写进去之后每次请求都会被重新发送，几轮就把窗口顶爆了。
     * 轨迹里留一条文字标记说明「这轮看过图」，让重启后或压缩之后仍然知道发生过什么。
     */
    public Outcome run(String session, String modelId, String userText,
                       List<ChatMessage.Image> images, Steering steering) throws Exception {
        boolean hasImages = images != null && !images.isEmpty();
        if (userText == null || userText.isBlank()) {
            if (!hasImages) throw new IllegalArgumentException("请输入问题");
            userText = "（我发了一张图片，请看图说明）";
        }
        Objects.requireNonNull(session, "需要一个会话标识");

        var messages = new ArrayList<ChatMessage>();
        String system = context.systemPrompt(session);
        if (system != null && !system.isBlank()) messages.add(ChatMessage.system(system));
        messages.addAll(HistoryReplay.prepare(transcript.history(session, config.historyMessages())));
        var user = hasImages ? ChatMessage.user(userText, List.copyOf(images)) : ChatMessage.user(userText);
        messages.add(user);
        transcript.append(session, List.of(hasImages
            ? ChatMessage.user(userText + "\n（附了 " + images.size() + " 张图片，图片内容本身不入库）")
            : user));

        var schemas = tools.schemas();
        String runId = UUID.randomUUID().toString();
        Usage lastUsage = Usage.NONE;
        int steps = 0;

        while (steps < config.maxSteps()) {
            steps++;
            listener.onStep(steps, config.maxSteps());
            var reply = askWithOverflowRecovery(session, modelId, messages, schemas, lastUsage, steering);
            if (reply.usage().known()) {
                lastUsage = reply.usage();
                transcript.recordUsage(session, lastUsage);
            }

            // Steering that arrived during the model call may invalidate its proposed actions.
            if (!steering.acceptReply(!reply.hasToolCalls())) {
                listener.onReplySuperseded();
                continue;
            }
            var assistant = ChatMessage.assistant(reply.text(), reply.toolCalls());
            messages.add(assistant);

            if (!reply.hasToolCalls()) {
                transcript.append(session, List.of(assistant));
                String text = reply.text().isBlank() ? "（模型没有返回正文）" : reply.text();
                listener.onFinal(text, steps, false);
                return new Outcome(text, steps, false, List.copyOf(messages));
            }

            // Persist the intent before any side effect, then answer every call.
            transcript.append(session, List.of(assistant));
            var calls = reply.toolCalls();
            String phaseId = runId + "-" + steps;
            var outputs = ExecutionModel.with(modelId, () -> executePhase(phaseId, calls));
            var results = new ArrayList<ChatMessage>(calls.size());
            var pictures = new ArrayList<ChatMessage>();
            var pictureMarkers = new ArrayList<ChatMessage>();
            for (int index = 0; index < calls.size(); index++) {
                var call = calls.get(index);
                var output = outputs.get(index);
                var result = ChatMessage.tool(call.id(), output.text());
                results.add(result);
                messages.add(result);
                listener.onToolCall(call, tools.find(call.name()).map(ToolSpec::risk).orElse(ToolSpec.Risk.FORBIDDEN),
                    output.text());
                if (output.hasImages()) {
                    // The bytes live only in this turn's request; the transcript keeps a text marker so a
                    // text-only model, a restart, or a compaction still sees that a picture was looked at.
                    pictures.add(ChatMessage.user("（这是 " + call.name() + " 读取的图片）", output.images()));
                    pictureMarkers.add(ChatMessage.user(marker(call, output)));
                }
            }
            messages.addAll(pictures);
            results.addAll(pictureMarkers);
            transcript.append(session, results);


        }

        // Out of steps: ask for a wrap-up with no tools, so partial work is reported instead of lost.
        var instruction = ChatMessage.user("已达到本轮工具调用上限（" + steps
            + " 步）。请不要再调用工具，直接用自然语言总结：已经完成了什么、当前结论、还有什么没做完。");
        while (true) {
            applySteering(session, messages, steering);
            var request = new ArrayList<>(messages);
            request.add(instruction);
            var wrapUp = askWithOverflowRecovery(session, modelId, request, List.of(), lastUsage, steering);
            if (!steering.acceptReply(true)) {
                listener.onReplySuperseded();
                continue;
            }
            String text = wrapUp.text().isBlank() ? "已达到工具调用上限，且未能生成总结。" : wrapUp.text();
            transcript.append(session, List.of(ChatMessage.assistant(text, null)));
            listener.onFinal(text, steps, true);
            return new Outcome(text, steps, true, List.copyOf(request));
        }
    }

    /** 把「刚压过」这件事播报一次，然后清空，避免同一次压缩被反复报。 */
    private void announceCompaction() {
        context.takeCompaction().ifPresent(compaction ->
            listener.onCompacted(compaction.beforeTokens(), compaction.afterTokens()));
    }

    private void applySteering(String session, List<ChatMessage> messages, Steering steering) throws Exception {
        var input = steering.drain();
        if (input.isEmpty()) return;
        var added = input.stream().map(entry -> ChatMessage.user(entry.message())).toList();
        transcript.append(session, added);
        messages.addAll(added);
        listener.onSteering(input);
    }

    /**
     * One model call, with a single recovery attempt for the one failure that is really our fault: the
     * prompt grew past the window. The provider's own wording is what identifies it, so the loop
     * compacts once and retries rather than making the user start a new conversation.
     */
    private ChatReply askWithOverflowRecovery(String session, String modelId, List<ChatMessage> messages,
                                              List<ToolSchema> schemas, Usage lastUsage, Steering steering) throws Exception {
        applySteering(session, messages, steering);
        if (context.shouldCompact(lastUsage, messages)) compactRequest(session, messages, lastUsage);
        try {
            return model.chat(modelId, List.copyOf(messages), schemas);
        } catch (Exception overflow) {
            if (!ChatModel.looksLikeOverflow(overflow.getMessage())) throw overflow;
            if (compactRequest(session, messages, lastUsage)) {
                try {
                    return model.chat(modelId, List.copyOf(messages), schemas);
                } catch (Exception retry) {
                    if (!ChatModel.looksLikeOverflow(retry.getMessage())) throw retry;
                }
            }
            if (spillDirectory == null) throw overflow;
            var recovery = ConversationCheckpoint.save(spillDirectory, messages);
            messages.clear();
            messages.addAll(recovery);
            transcript.append(session, List.of(recovery.getLast()));
            return model.chat(modelId, List.copyOf(messages), schemas);
        }
    }

    private boolean compactRequest(String session, List<ChatMessage> messages, Usage usage) {
        var compacted = context.compact(session, messages, usage);
        if (compacted == null || compacted.isEmpty() || compacted.equals(messages)) return false;
        var replacement = List.copyOf(compacted);
        messages.clear();
        messages.addAll(replacement);
        announceCompaction();
        return true;
    }

    private List<ToolResult> executePhase(String phaseId, List<ToolCall> calls) {
        listener.onPhaseProgress(phaseId, calls, "running");
        var invocations = new ArrayList<Invocation>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            var invocation = new Invocation(phaseId, phaseId + "-" + index, calls.get(index), new AtomicReference<>());
            invocations.add(invocation);
            emit(invocation, "planned");
        }
        var outputs = executeBatch(calls, invocations);
        listener.onPhaseProgress(phaseId, calls, outputs.stream().allMatch(ToolResult::succeeded) ? "succeeded" : "failed");
        return outputs;
    }

    /**
     * 执行一批工具调用，结果顺序与调用顺序严格一致。
     *
     * <p>并发只在整批都是「AUTO 风险且未命中硬红线」时发生。这样做的前提是那批调用既不会
     * 改磁盘也不执行命令，因此互相之间没有顺序依赖；一旦有一个调用需要确认或已经越线，
     * 整批退回串行，保持原有语义。
     */
    private List<ToolResult> executeBatch(List<ToolCall> calls, List<Invocation> invocations) {
        if (!parallelTools || calls.size() < 2 || !allIndependent(calls))
            return invocations.stream().map(this::executeCall).toList();

        listener.onToolBatch(calls.size());
        var tasks = new ArrayList<Callable<ToolResult>>(calls.size());
        for (var invocation : invocations) tasks.add(() -> executeCall(invocation));

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = pool.invokeAll(tasks);
            var outputs = new ArrayList<ToolResult>(futures.size());
            for (int index = 0; index < futures.size(); index++) {
                try {
                    outputs.add(futures.get(index).get());
                } catch (ExecutionException failure) {
                    var cause = failure.getCause();
                    outputs.add(finish(invocations.get(index), ToolResult.failed("工具执行失败："
                        + cause.getClass().getSimpleName()
                        + (cause.getMessage() == null ? "" : " " + cause.getMessage()))));
                }
            }
            return outputs;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return invocations.stream()
                .map(invocation -> finish(invocation, ToolResult.failed("工具批量执行被中断")))
                .toList();
        }
    }

    /**
     * 整批调用是否可以互相独立地跑。
     *
     * <p>三个条件缺一不可：工具存在、声明为 AUTO 风险、通过 {@link Gate#decide} 且判定为直接放行。
     * 第三条把硬红线也算进来了，所以哪怕某个 AUTO 工具的参数里出现了破坏性命令，这一批也不会并发。
     */
    private boolean allIndependent(List<ToolCall> calls) {
        for (var call : calls) {
            var spec = tools.find(call.name());
            if (spec.isEmpty() || spec.get().risk() != ToolSpec.Risk.AUTO) return false;
            if (gate.decide(spec.get(), call.arguments()).verdict() != Gate.Verdict.RUN) return false;
        }
        return true;
    }

    private ToolResult executeCall(Invocation invocation) {
        return finish(invocation, execute(invocation));
    }

    private void emit(Invocation invocation, String status) {
        listener.onToolProgress(invocation.phaseId(), invocation.id(), invocation.call(), status);
    }

    private ToolResult finish(Invocation invocation, ToolResult output) {
        var completed = invocation.result().compareAndExchange(null, output);
        if (completed == null)
            emit(invocation, output.succeeded() ? "succeeded" : "failed");
        return completed == null ? output : completed;
    }

    private ToolResult execute(Invocation invocation) {
        var call = invocation.call();
        var maybeSpec = tools.find(call.name());
        if (maybeSpec.isEmpty()) {
            listener.onBlocked(call, "没有「" + call.name() + "」这个工具，可能是需要一个还没加装的能力", "unknown");
            return ToolResult.failed("错误：不存在工具「" + call.name() + "」。可用工具："
                + String.join("、", tools.names()));
        }
        var spec = maybeSpec.get();
        var decision = gate.decide(spec, call.arguments());

        if (decision.verdict() == Gate.Verdict.DENY) {
            listener.onBlocked(call, decision.reason(), "denied");
            return ToolResult.failed("已拒绝执行：" + decision.reason() + "。请换一种安全的做法。");
        }

        // 本该向人确认却被掌握度直接放行：必须让界面知道，否则「少问一次」就是静默行为。
        if (decision.verdict() == Gate.Verdict.RUN && spec.risk() == ToolSpec.Risk.CONFIRM)
            listener.onMastered(call, decision.reason());

        if (decision.verdict() == Gate.Verdict.ASK) {
            boolean confirmed;
            try {
                confirmed = gate.confirm(call.name(), call.arguments(), decision.reason());
            } catch (Exception failure) {
                return ToolResult.failed("确认流程失败：" + describe(failure));
            }
            if (!confirmed) {
                // 人工否掉一次就把这个场景的信任清零：宁可重新问，也不拿旧信任去赌。
                gate.recordRefusal(spec, call.arguments());
                listener.onBlocked(call, "用户拒绝了这次调用", "refused");
                return ToolResult.failed("用户拒绝了这次调用。请换一种做法，或直接说明你需要什么。");
            }
            gate.recordApproval(spec, call.arguments());
        }

        emit(invocation, "running");
        try {
            var produced = spec.result(call.arguments());
            return new ToolResult(spill(call, spec, produced.text()), produced.images(), produced.succeeded());
        } catch (Exception failure) {
            String reason = describe(failure);
            if (looksLikeBoundary(reason)) listener.onBlocked(call, reason, "blocked");
            return ToolResult.failed("工具执行失败：" + reason);
        }
    }

    /**
     * 这条失败是不是「被边界挡住」而不是「工具自己出错」。
     *
     * <p>分清这两者的意义不同：本体只读、工作区围栏、角色白名单都是**用户能改**的约束，
     * 值得给他一个提示按钮；而一个空指针只会让人烦。
     */
    private static boolean looksLikeBoundary(String reason) {
        if (reason == null) return false;
        for (String marker : List.of("本体文件", "路径越出工作区", "回收目录", "当前角色", "职责范围",
                "没有这个角色", "只能写", "未读完的文件")) {
            if (reason.contains(marker)) return true;
        }
        return false;
    }

    /** A text stand-in for images, so the durable transcript stays text-only and honest. */
    private static String marker(ToolCall call, ToolResult output) {
        var sizes = new ArrayList<String>(output.images().size());
        for (var image : output.images())
            sizes.add(image.mediaType() + " " + (image.data().length / 1024) + "KB");
        return "（" + call.name() + " 返回了 " + output.images().size() + " 张图片："
            + String.join("、", sizes) + "；图片内容本身不入库）";
    }

    private String spill(ToolCall call, ToolSpec spec, String result) {
        String text = result == null ? "" : result;
        int limit = Math.min(spec.maxResultChars(), config.maxToolResultChars());
        if (text.length() <= limit) return text;
        String location = "(未能落盘)";
        if (spillDirectory != null) {
            try {
                Files.createDirectories(spillDirectory);
                Path file = Files.createTempFile(spillDirectory,
                    call.name().replaceAll("[^A-Za-z0-9_-]", "_") + "-", ".txt");
                Files.writeString(file, text, StandardCharsets.UTF_8);
                location = file.toAbsolutePath().toString();
            } catch (IOException failure) {
                location = "(落盘失败：" + failure.getClass().getSimpleName() + ")";
            }
        }
        return text.substring(0, limit) + "\n…(结果已截断：共 " + text.length()
            + " 字符，全文见 " + location + ")";
    }

    private static String describe(Exception failure) {
        return failure.getClass().getSimpleName()
            + (failure.getMessage() == null ? "" : " " + failure.getMessage());
    }
}
