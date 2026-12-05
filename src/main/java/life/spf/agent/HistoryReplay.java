package life.spf.agent;

import life.spf.model.ChatMessage;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Reconstruct complete tool rounds for the model without modifying the audit transcript. */
final class HistoryReplay {
    static List<ChatMessage> prepare(List<ChatMessage> history) {
        var restored = new ArrayList<ChatMessage>();
        var pending = new LinkedHashSet<String>();
        for (var message : history) {
            if (message.role() == ChatMessage.Role.TOOL) {
                if (pending.remove(message.toolCallId())) restored.add(message);
                continue;
            }
            finishRound(restored, pending);
            restored.add(message);
            for (var call : message.toolCalls()) pending.add(call.id());
        }
        finishRound(restored, pending);
        return restored;
    }

    private static void finishRound(List<ChatMessage> restored, LinkedHashSet<String> pending) {
        for (String id : pending)
            restored.add(ChatMessage.tool(id, "未记录工具结果，执行状态未知。请先核实实际状态。"));
        pending.clear();
    }
}
