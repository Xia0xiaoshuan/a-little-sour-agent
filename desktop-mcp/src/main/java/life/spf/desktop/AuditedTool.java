package life.spf.desktop;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

final class AuditedTool implements ToolCallback {
    private final ToolCallback delegate;
    private final Path ledger;
    AuditedTool(ToolCallback delegate,Path ledger) { this.delegate=delegate; this.ledger=ledger; }
    public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }

    public String call(String input) {
        String id = UUID.randomUUID().toString();
        record(id,"requested");
        try {
            String output = delegate.call(input);
            record(id,"completed");
            return output;
        } catch (RuntimeException failure) {
            record(id,"failed");
            throw failure;
        }
    }

    private void record(String id,String outcome) {
        String line = Instant.now() + "\t" + id + "\t" + getToolDefinition().name() + "\t" + outcome + "\n";
        synchronized (AuditedTool.class) {
            try (var channel=FileChannel.open(ledger,StandardOpenOption.CREATE,StandardOpenOption.WRITE,StandardOpenOption.APPEND,
                    LinkOption.NOFOLLOW_LINKS); var lock=channel.lock()) {
                var bytes=StandardCharsets.UTF_8.encode(line);
                while(bytes.hasRemaining()) channel.write(bytes);
                channel.force(false);
            } catch (java.io.IOException error) { throw new IllegalStateException("Desktop audit unavailable",error); }
        }
    }
}
