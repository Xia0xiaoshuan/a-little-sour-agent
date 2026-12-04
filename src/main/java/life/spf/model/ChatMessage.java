package life.spf.model;

import java.util.ArrayList;
import java.util.List;

/**
 * One conversation message in OpenAI chat-completions shape. Content is a list of parts so a single
 * message can carry text and images together; tool calls and tool results ride on the same type so a
 * whole multi-step agent turn is one flat list the model understands natively.
 *
 * <p>Text-only messages serialize as a plain string (widest provider compatibility); messages with
 * images serialize as a parts array. Nothing here decides policy — it is pure wire shape.
 */
public record ChatMessage(Role role, List<Part> parts, List<ToolCall> toolCalls, String toolCallId) {
    public enum Role { SYSTEM, USER, ASSISTANT, TOOL }

    public sealed interface Part permits Text, Image {}

    public record Text(String text) implements Part {}

    /** Raw image bytes; base64-encoded only when the request is serialized. */
    public record Image(String mediaType, byte[] data) implements Part {
        public Image {
            if (mediaType == null || mediaType.isBlank()) throw new IllegalArgumentException("图片需要 MIME 类型");
            if (data == null || data.length == 0) throw new IllegalArgumentException("图片内容为空");
        }
    }

    public ChatMessage {
        parts = parts == null ? List.of() : List.copyOf(parts);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        if (role == Role.TOOL && (toolCallId == null || toolCallId.isBlank()))
            throw new IllegalArgumentException("工具结果必须带上 tool_call_id");
    }

    public static ChatMessage system(String text) {
        return new ChatMessage(Role.SYSTEM, List.of(new Text(text)), null, null);
    }

    public static ChatMessage user(String text) {
        return new ChatMessage(Role.USER, List.of(new Text(text)), null, null);
    }

    public static ChatMessage user(String text, List<Image> images) {
        var parts = new ArrayList<Part>();
        if (text != null && !text.isEmpty()) parts.add(new Text(text));
        if (images != null) parts.addAll(images);
        if (parts.isEmpty()) throw new IllegalArgumentException("消息没有内容");
        return new ChatMessage(Role.USER, parts, null, null);
    }

    public static ChatMessage assistant(String text, List<ToolCall> toolCalls) {
        var parts = new ArrayList<Part>();
        if (text != null && !text.isEmpty()) parts.add(new Text(text));
        return new ChatMessage(Role.ASSISTANT, parts, toolCalls, null);
    }

    public static ChatMessage tool(String toolCallId, String content) {
        return new ChatMessage(Role.TOOL, List.of(new Text(content == null ? "" : content)), null, toolCallId);
    }

    /** Concatenated text parts; empty string when the message carries only images or tool calls. */
    public String text() {
        var out = new StringBuilder();
        for (var part : parts) {
            if (part instanceof Text t) {
                if (out.length() > 0) out.append('\n');
                out.append(t.text());
            }
        }
        return out.toString();
    }

    /** Image parts only, in order. */
    public List<Image> images() {
        var out = new ArrayList<Image>();
        for (var part : parts) if (part instanceof Image i) out.add(i);
        return List.copyOf(out);
    }

    /** A copy with its image parts dropped and an optional note appended (context eviction). */
    public ChatMessage withoutImages(String note) {
        if (images().isEmpty()) return this;
        var parts = new ArrayList<Part>();
        String text = text();
        String merged = note == null || note.isBlank() ? text : (text.isBlank() ? note : text + "\n" + note);
        if (!merged.isBlank()) parts.add(new Text(merged));
        return new ChatMessage(role, parts, toolCalls, toolCallId);
    }
}
