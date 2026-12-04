package life.spf.plugins.qq;

import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Persistent WebSocket client for the OneBot event stream (NapCat/Lagrange "forward WS"), for the
 * always-on mode: a live connection delivers each message the moment it arrives. Parsing is shared
 * with the HTTP path via {@link OneBotEvents}; this class is only the transport.
 *
 * <p>NOTE: a live connection needs a running bridge, so this is not exercised by the offline test
 * suite (the parser it delegates to is). Frames may be split, so text is buffered until a complete
 * JSON object arrives.
 */
public final class OneBotWebSocket implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI uri;
    private final String token;
    private final Set<Long> mutedGroups;
    private final Consumer<OneBotEvents.Parsed> sink;
    private volatile WebSocket socket;

    public OneBotWebSocket(String url, String token, Set<Long> mutedGroups, Consumer<OneBotEvents.Parsed> sink) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("Provide the OneBot WebSocket URL");
        this.uri = URI.create(url);
        this.token = token;
        this.mutedGroups = mutedGroups == null ? Set.of() : Set.copyOf(mutedGroups);
        this.sink = sink;
    }

    /** Connect and begin delivering parsed message events to the sink. */
    public void connect() throws Exception {
        var builder = HttpClient.newHttpClient().newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15));
        if (token != null && !token.isBlank()) builder.header("Authorization", "Bearer " + token);
        socket = builder.buildAsync(uri, new Listener()).join();
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override public void onOpen(WebSocket ws) { ws.request(1); }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String payload = buffer.toString();
                buffer.setLength(0);
                try {
                    OneBotEvents.parse(JSON.readTree(payload), mutedGroups).ifPresent(sink);
                } catch (RuntimeException ignored) {
                    // Non-message frames (heartbeats, action responses) are skipped.
                }
            }
            ws.request(1);
            return null;
        }
    }

    public void close() {
        WebSocket ws = socket;
        if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    }
}
