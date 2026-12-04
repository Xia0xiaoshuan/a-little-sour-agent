package life.spf.agent;

import life.spf.model.ChatMessage;
import life.spf.model.Usage;

import java.util.List;
import java.util.Optional;

/**
 * Supplies the two things the loop refuses to decide for itself: what goes in front of the conversation,
 * and when the conversation has grown too big to send.
 *
 * <p>Keeping this behind an interface means the loop can be tested with a fixed prompt and no
 * compaction, while the real implementation owns token budgets and summarisation.
 */
public interface ContextEngine {
    /** 一次实际发生的压缩：压缩前后的 token 估算。用来在界面上如实告诉用户「刚才压过」。 */
    record Compaction(int beforeTokens, int afterTokens) {
        public int saved() { return Math.max(0, beforeTokens - afterTokens); }
    }

    /** The system message for this session (identity, rules, tool guidance, recalled memory). */
    String systemPrompt(String session) throws Exception;

    /** True when the next request would be too large; the loop then calls {@link #compact}. */
    default boolean shouldCompact(Usage lastUsage, List<ChatMessage> messages) { return false; }

    /**
     * Return a smaller message list with the same meaning. Implementations must keep the system message
     * and the most recent turns intact; only the middle may be rewritten.
     */
    default List<ChatMessage> compact(String session, List<ChatMessage> messages, Usage lastUsage) {
        return messages;
    }

    /**
     * 取走「刚刚发生的那次压缩」。
     *
     * <p>一次性语义是刻意的：压缩是用户看得见的一件事，不能同一个事件被反复播报；
     * 实现方在 {@link #compact} 里记下，循环取走一次就清空。
     */
    default Optional<Compaction> takeCompaction() { return Optional.empty(); }

    /** A fixed prompt with no compaction — useful for tests and single-shot runs. */
    static ContextEngine of(String systemPrompt) {
        String prompt = systemPrompt == null ? "" : systemPrompt;
        return new ContextEngine() {
            @Override public String systemPrompt(String session) { return prompt; }
        };
    }
}
