package life.spf.plugins.qq;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

/**
 * Parses OneBot v11 message events (as emitted by NapCat/Lagrange over HTTP-post or WebSocket) into
 * {@link MessageInbox.Inbound}. This is the deterministic core of the receive path, shared by both
 * transports and fully testable offline from raw event JSON.
 *
 * <p>It classifies private vs group, detects @me (DIRECT) and @全体 (ALL), and marks a message from
 * a configured muted group as do-not-disturb so {@link MessageTriage} can down-weight it.
 */
public final class OneBotEvents {
    public record Parsed(MessageInbox.Inbound inbound, Long groupId) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Parse an event; empty unless it is a message event. {@code mutedGroups} marks DND groups. */
    public static Optional<Parsed> parse(JsonNode event, Set<Long> mutedGroups) {
        if (event == null || !"message".equals(event.path("post_type").asText("")))
            return Optional.empty();
        long selfId = event.path("self_id").asLong(0);
        String type = event.path("message_type").asText("");
        String id = event.path("message_id").asText("");
        if (id.isBlank()) return Optional.empty();
        long epoch = event.path("time").asLong(0);
        Instant at = epoch > 0 ? Instant.ofEpochSecond(epoch) : Instant.now();
        String sender = senderName(event);
        String body = body(event);

        if ("private".equals(type)) {
            var in = new MessageInbox.Inbound(id, sender, body, at,
                MessageInbox.Kind.PRIVATE, false, MessageInbox.Mention.DIRECT);
            return Optional.of(new Parsed(in, null));
        }
        if ("group".equals(type)) {
            long groupId = event.path("group_id").asLong(0);
            boolean dnd = mutedGroups != null && mutedGroups.contains(groupId);
            MessageInbox.Mention mention = mention(event, selfId);
            String who = sender == null || sender.isBlank() ? "群" + groupId : sender;
            var in = new MessageInbox.Inbound(id, who, body, at, MessageInbox.Kind.GROUP, dnd, mention);
            return Optional.of(new Parsed(in, groupId));
        }
        return Optional.empty();
    }

    /** Convenience: parse from a JSON string. */
    public static Optional<Parsed> parse(String json, Set<Long> mutedGroups) throws Exception {
        return parse(JSON.readTree(json), mutedGroups);
    }

    private static String senderName(JsonNode event) {
        JsonNode s = event.path("sender");
        String card = s.path("card").asText("");
        if (!card.isBlank()) return card;
        String nick = s.path("nickname").asText("");
        if (!nick.isBlank()) return nick;
        long uid = s.path("user_id").asLong(event.path("user_id").asLong(0));
        return uid == 0 ? null : String.valueOf(uid);
    }

    // DIRECT (@me) takes precedence over ALL (@everyone); otherwise NONE.
    private static MessageInbox.Mention mention(JsonNode event, long selfId) {
        boolean all = false;
        JsonNode message = event.path("message");
        if (message.isArray()) {
            for (JsonNode seg : message) {
                if (!"at".equals(seg.path("type").asText(""))) continue;
                String qq = seg.path("data").path("qq").asText("");
                if (qq.equals(String.valueOf(selfId))) return MessageInbox.Mention.DIRECT;
                if (qq.equalsIgnoreCase("all")) all = true;
            }
        } else {
            String raw = event.path("raw_message").asText(event.path("message").asText("")).toLowerCase(Locale.ROOT);
            if (selfId != 0 && raw.contains("[cq:at,qq=" + selfId)) return MessageInbox.Mention.DIRECT;
            if (raw.contains("[cq:at,qq=all")) all = true;
        }
        return all ? MessageInbox.Mention.ALL : MessageInbox.Mention.NONE;
    }

    // Prefer the array form's text segments; fall back to raw_message with CQ codes stripped.
    private static String body(JsonNode event) {
        JsonNode message = event.path("message");
        if (message.isArray()) {
            var sb = new StringBuilder();
            for (JsonNode seg : message) {
                if ("text".equals(seg.path("type").asText("")))
                    sb.append(seg.path("data").path("text").asText(""));
                else if ("at".equals(seg.path("type").asText(""))) {
                    String name = seg.path("data").path("name").asText("");
                    sb.append("@").append(name.isBlank() ? seg.path("data").path("qq").asText("") : name).append(' ');
                }
            }
            String text = sb.toString().strip();
            if (!text.isBlank()) return text;
        }
        String raw = event.path("raw_message").asText(message.isTextual() ? message.asText("") : "");
        return raw.replaceAll("\\[CQ:[^\\]]*\\]", " ").strip();
    }
}
