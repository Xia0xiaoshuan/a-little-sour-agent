package life.spf;

import life.spf.agent.Transcript;
import life.spf.model.ChatMessage;
import life.spf.model.Usage;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Wires the agent loop's durability contract onto the local store. */
final class MemoryTranscript implements Transcript {
    private final Memory memory;
    private final String scope;

    MemoryTranscript(Memory memory, String scope) {
        this.memory = memory;
        this.scope = scope;
    }

    @Override
    public void append(String session, List<ChatMessage> messages) throws SQLException {
        // One connection per data directory; a delegated child shares it with its parent.
        synchronized (memory) {
            memory.appendAgentMessages(scope, session, messages);
        }
    }

    @Override
    public List<ChatMessage> history(String session, int maxMessages) throws SQLException {
        List<ChatMessage> rows;
        synchronized (memory) {
            rows = memory.agentMessages(scope, session, maxMessages);
            if (rows.isEmpty()) {
                // 这个会话是在 agent_message 表之前就存在的（旧版本写的），
                // 直接返回空会让老对话接续时突然"失忆"。转成消息列表继续用。
                rows = fromLegacy(session, maxMessages);
            }
        }
        return trimToValidStart(rows);
    }

    /** 把旧 conversation 表里的问答对转成新契约的消息列表。 */
    private List<ChatMessage> fromLegacy(String session, int maxMessages) throws SQLException {
        var legacy = memory.messages(scope, session);
        if (legacy.isEmpty()) return List.of();
        var converted = new ArrayList<ChatMessage>(legacy.size());
        for (var message : legacy) {
            if (message.content() == null || message.content().isBlank()) continue;
            converted.add("assistant".equals(message.role())
                ? ChatMessage.assistant(message.content(), null)
                : ChatMessage.user(message.content()));
        }
        // 保留最近 maxMessages 条，且不要从 assistant 开始（那会变成无源之答）。
        int from = Math.max(0, converted.size() - Math.max(1, maxMessages));
        var window = new ArrayList<>(converted.subList(from, converted.size()));
        while (!window.isEmpty() && window.get(0).role() == ChatMessage.Role.ASSISTANT) window.remove(0);
        return List.copyOf(window);
    }

    /**
     * 按条数截断历史时，切口可能正好落在一轮工具调用中间，留下没有对应 tool_calls 的
     * 孤立工具结果。提供方会直接拒绝这种请求（HTTP 400：
     * "Messages with role 'tool' must be a response to a preceding message with 'tool_calls'"），
     * 所以把开头的孤立工具消息丢掉，让历史从一条能独立成立的消息开始。
     */
    static List<ChatMessage> trimToValidStart(List<ChatMessage> rows) {
        var kept = new ArrayList<>(rows);
        while (!kept.isEmpty() && kept.get(0).role() == ChatMessage.Role.TOOL) kept.remove(0);
        return List.copyOf(kept);
    }

    @Override
    public void recordUsage(String session, Usage usage) throws SQLException {
        synchronized (memory) {
            memory.recordAgentUsage(scope, session, usage);
        }
    }
}
