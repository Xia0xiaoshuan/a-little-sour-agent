package life.spf.plugins.qq;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Credentials;
import life.spf.ext.Inbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * QQ 私信回复这条学习回路（{@code workflows/qq-reply-loop.json}）的**步骤工具**。
 *
 * <p>分工和另外五棵树一样：树记得住「轮到哪一步、这一步凭什么算过、崩了从哪接上」，
 * 这里只负责每一步真的动一下手。五个工具对应六个节点（「等你确认」那一步不该挂工具——
 * 它不是一次自动执行，而是一次停顿）。
 *
 * <p>三条不变量，都靠**结构**而不是靠自觉：
 * <ol>
 *   <li><b>不确认不发。</b>唯一能发出消息的工具 {@code qq_reply_send} 是 CONFIRM 级
 *       （每一条都要人点头），而它在树里的全部传递前置正好是「收件→研判→起草→等你确认」。
 *       这个类里没有任何别的路径会碰 {@link QQTools.Sender}。</li>
 *   <li><b>发过了就不再发。</b>发送前先按幂等键落一条 {@code SENDING} 意图，发完改 {@code SENT} 并记回执。
 *       结果不确定（桥超时、进程被杀）就停在 {@code UNKNOWN}：同一棵树重放时它会拒绝再发，
 *       要人先去 QQ 里看一眼，再显式 {@code retry=true}。</li>
 *   <li><b>只有真发出去的正文才能当措辞示例。</b>回流那一步读的是 {@code SENT} 回执里的正文，
 *       不是草稿——一句没发出去的话进不了人设。</li>
 * </ol>
 *
 * <p>它和 {@code QQExtension} 的路由共用同一套桥、发送器、草稿缓存与表：**没有第二条发消息的路**。
 */
final class QQLearningTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final QQExtension extension;

    QQLearningTools(QQExtension extension) {
        this.extension = extension;
    }

    void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("qq_reply_accept")
                .description("把一条 QQ 消息收进本地收件箱并按来意判一遍（走内核同一条收件流水线）。"
                    + "同一编号重复投递只会留一条，第二次什么也不会派生。不会发任何消息。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "QQ 消息的原始编号（OneBot message_id）"),
                    ToolSpec.Param.optional("body", "string", "消息正文；已经在收件箱里的可以不给"),
                    ToolSpec.Param.optional("sender", "string", "对方昵称/号码，只用于记录"),
                    ToolSpec.Param.optional("kind", "string", "private 或 group，默认 private"),
                    ToolSpec.Param.optional("mention", "string", "direct / all / none，群聊里要点名你才值得回"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(4_000)
                .handler(arguments -> accept(arguments))
                .build())
            .add(ToolSpec.of("qq_reply_intent")
                .description("研判一条已收下的消息要不要回：结合「私聊/群里点名/免打扰」和与你记忆的印证，"
                    + "给出要回、可以放着、还是噪音，并写清理由。只读，不发消息。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "QQ 消息编号"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(4_000)
                .handler(arguments -> intent(id(arguments)))
                .build())
            .add(ToolSpec.of("qq_reply_draft")
                .description("为一条消息起草回复正文，只写不存也不发。同一个会话已确认的措辞示例会被带进提示里；"
                    + "同一条消息已有草稿就直接用，不再问模型。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "QQ 消息编号"),
                    ToolSpec.Param.optional("model", "string", "用哪个模型写；留空用默认"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(6_000)
                .handler(arguments -> draft(arguments))
                .build())
            .add(ToolSpec.of("qq_reply_send")
                .description("把一句已经拟好的正文发给这条消息原本的会话，并取回执。这是对外动作，发出后收不回来，"
                    + "所以必须由人确认。同一个幂等键只会发一次：崩在发送与记录之间时不会重发。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "QQ 消息编号（会话由桥现场核实，不信调用方给的号码）"),
                    ToolSpec.Param.required("text", "string", "要发的正文"),
                    ToolSpec.Param.required("idempotencyKey", "string",
                        "幂等键，tree_next 会给（任务编号:节点编号）；重跑同一步必须沿用同一个键"),
                    ToolSpec.Param.optional("retry", "boolean",
                        "上一次结果不确定、你去 QQ 看过确认没发出去，才用 true 重发"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(2_000)
                .handler(arguments -> send(arguments))
                .build())
            .add(ToolSpec.of("qq_reply_example")
                .description("把这条消息**已经发出去**的正文记成这场会话的措辞示例，下次起草就借它的语气。"
                    + "没有发送回执就拒绝——没发出去的话不能进人设。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "QQ 消息编号"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(2_000)
                .handler(arguments -> example(id(arguments)))
                .build());
    }

    // ---- 收件 ------------------------------------------------------------------------------------

    /**
     * 收件：走的还是 {@link MessageWorkflow} 那条流水线（收件行 + 派生待办 + 状态流转同一个事务），
     * 幂等由内核的收件端口裁决。这里**不新造**一套去重。
     */
    private String accept(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String id = text(args, "id").strip();
        if (id.isBlank()) throw new IllegalArgumentException("需要 id：QQ 消息的原始编号");
        boolean group = "group".equalsIgnoreCase(text(args, "kind"));
        var message = new MessageInbox.Inbound(id, text(args, "sender"), text(args, "body"), Instant.now(),
            group ? MessageInbox.Kind.GROUP : MessageInbox.Kind.PRIVATE, args.path("dnd").asBoolean(false),
            mention(text(args, "mention"), group));

        var workflow = new MessageWorkflow(extension.context().facts(), extension.scope(),
            extension.context().inbox());
        var digest = workflow.process("qq", () -> List.of(message));
        if (digest.ingested() == 0)
            return "这条消息已经在本地收件箱里了（同一编号幂等：没有再派生任何东西，也不会再回一遍）。";
        var item = digest.items().getFirst();
        return "新收下 QQ 消息 " + id + "。\n来意：" + item.verdict().relevance() + "（" + item.verdict().reason() + "）"
            + (item.taskSubject() == null ? "" : "\n已记成待办：" + item.taskSubject())
            + "\n下一步：要回的话起草正文，然后等你确认。";
    }

    private static MessageInbox.Mention mention(String value, boolean group) {
        String wanted = value == null ? "" : value.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (wanted) {
            case "all" -> MessageInbox.Mention.ALL;
            case "none" -> MessageInbox.Mention.NONE;
            case "direct" -> MessageInbox.Mention.DIRECT;
            // 私聊本来就等于「在找你」；群里不说清就按「没点名」处理，免得把群闲聊当任务。
            default -> group ? MessageInbox.Mention.NONE : MessageInbox.Mention.DIRECT;
        };
    }

    // ---- 研判 ------------------------------------------------------------------------------------

    private String intent(String id) throws Exception {
        var stored = stored(id);
        var verdict = new MessageTriage(extension.context().facts(), extension.scope()).assess(stored);
        var out = new StringBuilder("这条消息的来意：").append(verdict.relevance()).append('\n')
            .append("理由：").append(verdict.reason()).append('\n');
        if (!verdict.matchedMemory().isEmpty())
            out.append("与你记忆相印证：").append(String.join("、", verdict.matchedMemory())).append('\n');
        out.append(verdict.relevance() == MessageTriage.Relevance.RELEVANT
            ? "下一步：起草回复（起草不会发出去，发之前还要你确认）。"
            : "下一步：可以放着不回。要回也照样得先起草、再等你确认。");
        return out.toString();
    }

    /**
     * 找这条消息「说了什么」。
     *
     * <p>先看内核收件表里本项目真的建过任务的投影（那是正常路径）；没有再退回待处理队列
     * ——群里没点名你的消息不会建任务，但它仍然可能在收件箱里等着人看一眼。
     */
    private MessageInbox.Stored stored(String id) throws Exception {
        var rows = extension.store().projectQQ(extension.scope(), false, id);
        if (!rows.isEmpty()) return rows.getFirst();
        for (var item : extension.context().inbox().pending("qq", 500)) {
            var message = item.message();
            if (!id.equals(message.externalId())) continue;
            return new MessageInbox.Stored(message.channel(), message.externalId(), message.sender(),
                message.body(), message.received(), item.status().name().toLowerCase(java.util.Locale.ROOT),
                message.kind() == Inbox.Kind.GROUP ? MessageInbox.Kind.GROUP : MessageInbox.Kind.PRIVATE,
                message.doNotDisturb(),
                switch (message.mention()) {
                    case DIRECT -> MessageInbox.Mention.DIRECT;
                    case ALL -> MessageInbox.Mention.ALL;
                    case NONE -> MessageInbox.Mention.NONE;
                });
        }
        throw new IllegalArgumentException("本地找不到这条 QQ 消息：" + id + "（先用 qq_reply_accept 收下它）");
    }

    // ---- 起草 ------------------------------------------------------------------------------------

    private String draft(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String id = text(args, "id").strip();
        if (id.isBlank()) throw new IllegalArgumentException("需要 id：QQ 消息编号");
        String cached = extension.store().cachedDraft(extension.scope(), id);
        if (!cached.isEmpty()) return "这条消息已经有草稿了（不再问模型，也不会自己发出去）：\n" + cached;

        var destination = extension.bridge().destination(messageId(id));
        String draft = extension.prepareDraft(id, QQExtension.peerOf(destination), text(args, "model").strip());
        return "起草好了（只存本地，一个字都没发出去）：\n" + draft
            + "\n下一步：等你确认之后再发——不确认就不发。";
    }

    // ---- 发送（唯一一条能发消息的路，且必须人点头） -------------------------------------------------

    private String send(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String id = text(args, "id").strip();
        String body = text(args, "text").strip();
        String key = text(args, "idempotencyKey").strip();
        boolean retry = args.path("retry").asBoolean(false);
        if (id.isBlank()) throw new IllegalArgumentException("需要 id：QQ 消息编号");
        if (body.isBlank()) throw new IllegalArgumentException("需要 text：要发的正文");
        if (key.isBlank())
            throw new IllegalArgumentException("需要 idempotencyKey（tree_next 会给，形如 任务编号:节点编号）："
                + "没有它就证明不了「这一步已经发过」，崩一次就会重发一遍");
        Credentials.check(body);

        String scope = extension.scope();
        var existing = extension.store().sentReceipt(scope, key);
        if (existing.isPresent()) {
            var sent = existing.get();
            if (sent.delivered())
                return "同一个幂等键已经发过了（回执：" + sent.receipt() + "），这次没有重发：\n" + sent.text();
            if (!retry)
                throw new IllegalStateException("上一次发送结果不确定（记录：" + sent.receipt() + "），可能已经发出去了。"
                    + "先到 QQ 里看一眼：真发出去了就别再发；确认没发出去，再用 retry=true 重发这一次");
            extension.store().forgetReceipt(scope, key);
        }

        // 会话由桥现场核实，不信调用方给的号码：页面上的群号可能是几分钟前的，消息发出去收不回来。
        var destination = extension.bridge().destination(messageId(id));
        boolean group = "group".equals(destination.kind());
        String peer = QQExtension.peerOf(destination);
        extension.store().claimSend(scope, key, id, peer, body);
        String receipt;
        try {
            receipt = extension.sender().send(destination.id(), body, group);
        } catch (Exception failure) {
            // 结果不确定：留着那条 SENDING 记录，下次来问，绝不自动重发。
            extension.store().markUnknown(scope, key, describe(failure));
            throw new IllegalStateException("发送结果不确定（" + describe(failure) + "）。"
                + "已留下一条待核对的记录，不会自动重发；去 QQ 里看一眼再决定", failure);
        }
        extension.store().markSent(scope, key, receipt);
        return "已发出到" + (group ? "群 " : "QQ ") + destination.id() + "（回执：" + receipt + "）。\n"
            + "下一步：把这句确认过的正文回流成措辞示例。";
    }

    // ---- 回流示例 --------------------------------------------------------------------------------

    private String example(String id) throws Exception {
        Optional<MessageInbox.Sent> sent = extension.store().sentForMessage(extension.scope(), id);
        if (sent.isEmpty())
            throw new IllegalStateException("这条消息还没有「确实发出去」的回执，不能把没发出去的话当成措辞示例");
        var recorded = sent.get();
        extension.store().example(extension.scope(), recorded.peer(), recorded.text());
        return "已把这句确认过的正文记成 " + recorded.peer() + " 这场会话的措辞示例：\n" + recorded.text();
    }

    // ---- 小工具 ---------------------------------------------------------------------------------

    private static String id(String argumentsJson) throws Exception {
        String id = text(JSON.readTree(argumentsJson), "id").strip();
        if (id.isBlank()) throw new IllegalArgumentException("需要 id：QQ 消息编号");
        return id;
    }

    /** OneBot 的消息编号是数字；不是数字就说明这不是 QQ 的消息编号，当场说清楚。 */
    private static long messageId(String id) {
        try {
            long value = Long.parseLong(id.strip());
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("QQ 消息编号必须是数字，收到：" + id);
        }
    }

    private static String text(JsonNode args, String name) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? "" : node.asText("");
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : " " + message);
    }
}
