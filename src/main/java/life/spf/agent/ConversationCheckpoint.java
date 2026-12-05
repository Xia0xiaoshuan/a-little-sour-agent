package life.spf.agent;

import life.spf.model.ChatMessage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Text-only recovery when the provider rejects even the normal compacted prompt. */
final class ConversationCheckpoint {
    static List<ChatMessage> save(Path directory, List<ChatMessage> history) throws IOException {
        Path file = Files.createTempFile(directory, "conversation-", ".md");
        var request = new ArrayList<ChatMessage>();
        String latestTask = "";
        var recent = new ArrayDeque<String>();
        try (var writer = Files.newBufferedWriter(file)) {
            for (var message : history) {
                String body = message.text();
                writer.write("## " + message.role() + "\n" + body + "\n");
                for (var call : message.toolCalls()) writer.write(call + "\n");
                if (message.role() == ChatMessage.Role.SYSTEM) {
                    request.add(message);
                    continue;
                }
                if (message.role() == ChatMessage.Role.USER) latestTask = excerpt(body, 2500);
                if (recent.size() == 4) recent.removeFirst();
                recent.add(message.role() + ": " + excerpt(body, 500));
            }
        }
        request.add(ChatMessage.user("Conversation checkpoint: " + file.toAbsolutePath()
            + "\nRecent conversation excerpts:\n" + String.join("\n", recent)
            + "\nLatest user input:\n" + latestTask));
        return request;
    }

    private static String excerpt(String text, int limit) {
        return text.length() <= limit ? text
            : text.substring(0, limit / 2) + " … " + text.substring(text.length() - limit / 2);
    }
}
