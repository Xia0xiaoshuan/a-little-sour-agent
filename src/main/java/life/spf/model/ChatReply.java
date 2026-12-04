package life.spf.model;

import java.util.List;

/**
 * One model response. Either it carries text (the turn's answer) or tool calls (the loop must run
 * them and continue), or both. {@code limited} means the provider hit the output ceiling, so the text
 * is a prefix of what the model wanted to say — the caller should surface that instead of hiding it.
 */
public record ChatReply(String text, List<ToolCall> toolCalls, Usage usage, boolean limited) {
    public ChatReply {
        text = text == null ? "" : text;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        usage = usage == null ? Usage.NONE : usage;
    }

    public boolean hasToolCalls() { return !toolCalls.isEmpty(); }

    public static ChatReply of(String text) {
        return new ChatReply(text, null, null, false);
    }
}
