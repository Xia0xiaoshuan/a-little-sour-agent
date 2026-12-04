package life.spf.plugins.qq;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Credentials;

import java.util.List;

/**
 * 让对话里的智能体也能回 QQ 消息。
 *
 * <p>原来只有 {@code qq listen} 那个进程内部能发消息（它走老的 {@code ActionLoop}），
 * 而工作台里的对话智能体只有只读的 {@code qq_recent}——于是引用 {@code reply-group} 的
 * 工作流在对话里会显示「缺少工具」，用户看到的是一脸问号。同一个能力，两个进程各有一套工具，
 * 这才是那个问题的根。
 *
 * <p>两个工具都是 CONFIRM 级：给真人发消息是不可撤回的对外动作，必须逐条问。
 * 开了「完全放开」才会不问，那是用户在设置里明确选过的。
 */
public final class ReplyTools {
    private final QQTools.Sender sender;

    public ReplyTools(QQTools.Sender sender) {
        this.sender = sender;
    }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("reply_private")
                .description("给某个 QQ 好友发一条私聊消息。这是对外动作，发出后收不回来。"
                    + "发之前先确认对象和措辞；不确定就先问用户。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("target", "string", "对方的 QQ 号"),
                    ToolSpec.Param.required("text", "string", "要发的正文"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(2_000)
                .handler(arguments -> reply(arguments, false))
                .build())
            .add(ToolSpec.of("reply_group")
                .description("往某个 QQ 群发一条消息。这是对外动作，发出后收不回来；"
                    + "群里有很多人看着，发之前务必确认群号和措辞。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("target", "string", "群号"),
                    ToolSpec.Param.required("text", "string", "要发的正文"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(2_000)
                .handler(arguments -> reply(arguments, true))
                .build());
    }

    private String reply(String argumentsJson, boolean group) throws Exception {
        var args = new tools.jackson.databind.ObjectMapper().readTree(argumentsJson);
        String target = text(args, "target").strip();
        String text = text(args, "text").strip();
        if (target.isEmpty() || text.isEmpty())
            throw new IllegalArgumentException("需要 target（" + (group ? "群号" : "QQ 号") + "）和 text（正文）");
        if (!target.matches("\\d{4,20}"))
            throw new IllegalArgumentException("target 必须是数字" + (group ? "群号" : "QQ 号") + "，收到：" + target);
        Credentials.check(text);
        String result = sender.send(target, text, group);
        String where = group ? "群 " + target : "QQ " + target;
        return result == null || result.isBlank() ? "已发送到" + where : "已发送到" + where + "：" + result;
    }

    private static String text(tools.jackson.databind.JsonNode args, String name) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? "" : node.asText("");
    }
}
