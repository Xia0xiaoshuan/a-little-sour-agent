package life.spf.model;

import java.util.List;
import java.util.Locale;

/**
 * The one contract the agent loop needs from a provider: given a flat message list and the tools the
 * agent may use, produce either text or a batch of tool calls. Implementations own transport,
 * streaming, retries and credentials; they never decide policy or execute anything.
 */
public interface ChatModel {
    /**
     * @param model    provider model id (already resolved by the caller)
     * @param messages full conversation, oldest first; may contain image parts
     * @param tools    tool declarations; empty list means a plain completion with no tool access
     */
    ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) throws Exception;

    static boolean looksLikeOverflow(String message) {
        if (message == null) return false;
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("context length") || lower.contains("context_length")
            || lower.contains("maximum context") || lower.contains("too many tokens")
            || lower.contains("too long") || lower.contains("prompt is too large")
            || lower.contains("exceeds the maximum");
    }
}
