package life.spf.agent;

import life.spf.model.ChatMessage;
import life.spf.model.Usage;

import java.util.ArrayList;
import java.util.List;

/**
 * Durable record of a conversation. The loop calls {@link #append} <em>before</em> running any tool, so
 * a crash mid-tool still leaves the intent on disk and recovery can see what was about to happen rather
 * than replaying a turn from nothing.
 */
public interface Transcript {
    /** Must be durable on return. Called with small deltas, possibly several times per turn. */
    void append(String session, List<ChatMessage> messages) throws Exception;

    /** Most recent messages, oldest first. Must not return more than {@code maxMessages}. */
    List<ChatMessage> history(String session, int maxMessages) throws Exception;

    /** Real token counts from the provider, used to trigger compaction honestly. */
    void recordUsage(String session, Usage usage) throws Exception;

    /** Process-local transcript for tests and one-off runs. */
    static Transcript inMemory() { return new MemoryTranscript(); }

    /** Default in-memory implementation. */
    final class MemoryTranscript implements Transcript {
        private final List<ChatMessage> messages = new ArrayList<>();
        private final java.util.Map<String, List<ChatMessage>> sessions = new java.util.HashMap<>();
        private Usage usage = Usage.NONE;

        @Override
        public synchronized void append(String session, List<ChatMessage> delta) {
            sessions.computeIfAbsent(session, key -> new ArrayList<>()).addAll(delta);
            messages.addAll(delta);
        }

        @Override
        public synchronized List<ChatMessage> history(String session, int maxMessages) {
            var history = sessions.getOrDefault(session, List.of());
            int from = Math.max(0, history.size() - Math.max(0, maxMessages));
            return List.copyOf(history.subList(from, history.size()));
        }

        @Override
        public synchronized void recordUsage(String session, Usage reported) {
            if (reported != null && reported.known()) usage = reported;
        }

        public synchronized Usage lastUsage() { return usage; }

        public synchronized List<ChatMessage> all() { return List.copyOf(messages); }
    }
}
