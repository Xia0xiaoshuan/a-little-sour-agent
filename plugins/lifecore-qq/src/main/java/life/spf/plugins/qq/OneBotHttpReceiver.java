package life.spf.plugins.qq;

import com.sun.net.httpserver.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Loopback HTTP endpoint that NapCat/Lagrange POSTs OneBot events to (the "HTTP post" transport).
 * Each message event is parsed by {@link OneBotEvents} and handed to a sink (typically feeding
 * {@link MessageInbox}). Suited to the "deal with it in batches later" mode: the bridge pushes and
 * the inbox accumulates. Bound to 127.0.0.1 only.
 *
 * <p>The HTTP handling is covered offline by posting synthetic events; a real bridge just points its
 * event URL at this port.
 */
public final class OneBotHttpReceiver implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService workers = Executors.newSingleThreadExecutor();
    private final String secret;
    private final Set<Long> mutedGroups;
    private final Consumer<OneBotEvents.Parsed> sink;

    /**
     * @param port 0 picks a free port; @param secret optional OneBot signature/token check (null to skip);
     * @param mutedGroups group ids to flag as do-not-disturb; @param sink receives each parsed message.
     */
    public OneBotHttpReceiver(int port, String secret, Set<Long> mutedGroups, Consumer<OneBotEvents.Parsed> sink) throws IOException {
        this.secret = secret;
        this.mutedGroups = mutedGroups == null ? Set.of() : Set.copyOf(mutedGroups);
        this.sink = sink;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() { return server.getAddress().getPort(); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
            byte[] raw = exchange.getRequestBody().readNBytes(1_048_577);
            if (raw.length > 1_048_576) { exchange.sendResponseHeaders(413, -1); return; }
            // Optional shared-secret header check (OneBot sends X-Self-ID etc.; a token guards the sink).
            if (secret != null && !secret.isBlank()) {
                String got = exchange.getRequestHeaders().getFirst("Authorization");
                if (!("Bearer " + secret).equals(got) && !signed(raw, exchange.getRequestHeaders().getFirst("X-Signature"))) { exchange.sendResponseHeaders(401, -1); return; }
            }
            Optional<OneBotEvents.Parsed> parsed;
            try {
                JsonNode event = JSON.readTree(raw);
                parsed = OneBotEvents.parse(event, mutedGroups);
            } catch (RuntimeException malformed) {
                exchange.sendResponseHeaders(400, -1); return;
            }
            try { parsed.ifPresent(sink); }
            catch (RuntimeException failure) { exchange.sendResponseHeaders(500, -1); return; }
            // OneBot accepts an empty 200 as "received"; we handle side effects in the sink.
            exchange.sendResponseHeaders(204, -1);
        }
    }

    private boolean signed(byte[] raw, String signature) {
        if (signature == null || !signature.startsWith("sha1=")) return false;
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            return java.security.MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(signature.substring(5)));
        } catch (IllegalArgumentException invalid) {
            return false;
        } catch (java.security.GeneralSecurityException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    public void close() { server.stop(0); workers.shutdownNow(); }
}
