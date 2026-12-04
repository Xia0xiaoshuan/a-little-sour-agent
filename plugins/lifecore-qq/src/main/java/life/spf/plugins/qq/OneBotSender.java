package life.spf.plugins.qq;

import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/**
 * Real QQ send adapter over the OneBot v11 HTTP API (as exposed by bridges such as NapCat/Lagrange).
 * Implements {@link QQTools.Sender}: a private reply calls {@code /send_private_msg}, a group reply
 * calls {@code /send_group_msg}. The bridge runs locally against the user's own account.
 *
 * <p>NOTE: this performs live network calls to the bridge, so it can only be exercised with a running
 * NapCat instance — it is intentionally not covered by the offline test suite. The receive direction
 * (events the bridge pushes) is a separate transport decision (HTTP post / websocket) and is wired as
 * a {@link MessageInbox.Source} once the bridge is configured.
 */
public final class OneBotSender implements QQTools.Sender, QQBridge {
    private final String base;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();

    /** @param baseUrl e.g. http://127.0.0.1:3000 ; @param accessToken OneBot access token, or null. */
    public OneBotSender(String baseUrl, String accessToken) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("Provide the OneBot base URL");
        this.base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = accessToken;
    }

    @Override public String send(String target, String text, boolean group) throws Exception {
        String action = group ? "/send_group_msg" : "/send_private_msg";
        var payload = group ? Map.<String,Object>of("group_id", Long.parseLong(target), "message", text, "auto_escape", true)
                            : Map.<String,Object>of("user_id", Long.parseLong(target), "message", text, "auto_escape", true);
        var data = call(action, payload);
        String id = data.path("message_id").asText("");
        if (id.isBlank()) throw new IllegalStateException("Missing OneBot message ID");
        return "message_id=" + id;
    }

    record Destination(String kind, String id) {}
    /** 「这条消息原本来自哪个会话」：实现 {@link QQBridge} 的查询那一半。 */
    @Override public Destination destination(long messageId) throws Exception {
        var data = call("/get_msg", Map.of("message_id", messageId));
        if (!Long.toString(messageId).equals(data.path("message_id").asText("")))
            throw new IllegalStateException("原消息编号不匹配");
        String kind = data.path("message_type").asText("");
        long id = switch (kind) {
            case "group" -> data.path("group_id").asLong(0);
            case "private" -> data.path("sender").path("user_id").asLong(0);
            default -> 0;
        };
        if (id <= 0) throw new IllegalStateException("无法确定原会话");
        return new Destination(kind, Long.toString(id));
    }

    record Line(String id,boolean outgoing,String text) {}
    @Override public java.util.List<Line> privateHistory(String peer) throws Exception {
        long self=call("/get_login_info",Map.of()).path("user_id").asLong(0);
        if(self<=0)throw new IllegalStateException("QQ 登录状态不可用");
        var data=call("/get_friend_msg_history",Map.of("user_id",Long.parseLong(peer),"count",30));
        var messages=data.path("messages");
        if(!messages.isArray())throw new IllegalStateException("QQ 未返回私聊历史");
        var result=new java.util.ArrayList<Line>();
        for(var msg:messages){
            long sender=msg.path("sender").path("user_id").asLong(0);
            if(sender!=self && sender!=Long.parseLong(peer))continue;
            var text=new StringBuilder();
            for(var part:msg.path("message"))
                if("text".equals(part.path("type").asText("")))text.append(part.path("data").path("text").asText(""));
            String id=msg.path("message_id").asText("");
            if(!id.isBlank() && !text.toString().isBlank())result.add(new Line(id,sender==self,text.substring(0,Math.min(1000,text.length()))));
        }
        return result;
    }

    private tools.jackson.databind.JsonNode call(String action, Map<String,?> payload) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + action))
            .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)));
        if (token != null && !token.isBlank()) builder.header("Authorization", "Bearer " + token);
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("OneBot HTTP " + response.statusCode());
        var node = json.readTree(response.body());
        if (!"ok".equals(node.path("status").asText("")) || node.path("retcode").asInt(-1) != 0)
            throw new IllegalStateException("NapCat 请求失败，返回码 " + node.path("retcode").asInt(-1));
        return node.path("data");
    }
}
