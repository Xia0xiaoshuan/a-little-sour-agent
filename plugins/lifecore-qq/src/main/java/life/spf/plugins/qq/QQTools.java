package life.spf.plugins.qq;

import life.spf.ActionLoop;
import life.spf.ext.Credentials;

import java.util.*;

/**
 * Reply tools for QQ, plugged into the {@link ActionLoop}. Sending a message is an outbound action,
 * so both reply tools are {@link ActionLoop.Risk#CONFIRM}: the first replies of a given kind wait
 * for your confirmation, and once that scenario is mastered they self-confirm. Anything that leaves
 * a lasting footprint beyond a chat reply (adding friends, sending files) is {@link ActionLoop.Risk#FORBIDDEN}.
 *
 * <p>The actual network send is a {@link Sender} port; the real NapCat/OneBot bridge is one
 * implementation. The argument format is {@code target|text} (a user id / group id, then the reply).
 */
public final class QQTools {
    /** Performs the actual send. {@code group} distinguishes a group target from a private one. */
    public interface Sender {
        String send(String target, String text, boolean group) throws Exception;
    }

    private final Sender sender;
    public QQTools(Sender sender) { this.sender = sender; }

    public Map<String,ActionLoop.Tool> registry() {
        var map = new LinkedHashMap<String,ActionLoop.Tool>();
        map.put("reply-private", arg -> reply(arg, false));
        map.put("reply-group", arg -> reply(arg, true));
        return map;
    }

    /** Reply tools need confirmation and can earn autonomy; friend/file actions are blocked. */
    public static final ActionLoop.RiskPolicy POLICY = tool -> switch (tool) {
        case "reply-private", "reply-group" -> ActionLoop.Risk.CONFIRM;
        case "add-friend", "send-file" -> ActionLoop.Risk.FORBIDDEN;
        default -> ActionLoop.Risk.FORBIDDEN;
    };

    private String reply(String argument, boolean group) throws Exception {
        int bar = argument.indexOf('|');
        if (bar <= 0 || bar == argument.length() - 1)
            throw new IllegalArgumentException("Reply argument must be 'target|text'");
        String target = argument.substring(0, bar).trim();
        String text = argument.substring(bar + 1).trim();
        if (target.isEmpty() || text.isEmpty()) throw new IllegalArgumentException("Reply needs a target and non-empty text");
        Credentials.check(text);
        String result = sender.send(target, text, group);
        return result == null ? "sent" : result;
    }
}
