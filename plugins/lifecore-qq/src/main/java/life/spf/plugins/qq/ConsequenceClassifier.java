package life.spf.plugins.qq;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Independent rule that decides how consequential a reply would be. This is the "consequence" half
 * of the auto-send gate, kept separate from any model so a drafting model can never talk the system
 * into sending something risky: the model may write the draft, but these rules alone decide the tier.
 *
 * <p>LOW is reserved for a plain acknowledgement/notification in a private chat. Anything that
 * commits the user, invites them, touches money or personal information, or arrives in a group is
 * HIGH and therefore may never be auto-sent — it is always left as a draft for the user.
 */
public final class ConsequenceClassifier {
    public enum Tier { LOW, HIGH }
    public record Verdict(Tier tier, String category, String reason) {}

    private record Rule(String category, String reason, Pattern pattern) {}

    // Order matters only for which reason is reported; any match forces HIGH.
    private static final List<Rule> HIGH_RULES = List.of(
        new Rule("money", "涉及金钱往来", Pattern.compile("(?i)转账|红包|付款|收款|借钱|还钱|打钱|报销|汇款|\\d+\\s*(元|块|块钱|万|rmb)")),
        new Rule("privacy", "涉及个人隐私信息", Pattern.compile("(?i)身份证|手机号|电话号码|家庭住址|银行卡|验证码|密码|工资|薪资|生日|学号|证件|\\d{11}|\\d{15,19}")),
        new Rule("commitment", "包含承诺或交付", Pattern.compile("(?i)我(来|帮你|会|负责|保证|答应|一定)|交给我|包在我|截止|deadline|提交|交稿|搞定|按时")),
        new Rule("invite", "可能是邀约", Pattern.compile("(?i)约|聚|见面|一起去|出来|请你|邀请|聚餐|吃饭|喝(酒|茶)|打球|开黑|看电影|要不要")));

    /**
     * Classify a reply target for the auto-SEND gate. A group message is always HIGH (groups must
     * never be answered autonomously); otherwise the content rules decide.
     */
    public Verdict classify(String body, MessageInbox.Kind kind) {
        if (kind == MessageInbox.Kind.GROUP)
            return new Verdict(Tier.HIGH, "group", "群聊消息，一律人工确认");
        return classifyContent(body);
    }

    /**
     * Classify by message content alone, ignoring whether it is a group. Used when the outcome is
     * only a draft for the user (not an autonomous send), so group context should not force HIGH.
     */
    public Verdict classifyContent(String body) {
        String text = body == null ? "" : body;
        for (Rule rule : HIGH_RULES) {
            if (rule.pattern().matcher(text).find())
                return new Verdict(Tier.HIGH, rule.category(), rule.reason());
        }
        return new Verdict(Tier.LOW, "notify", "普通文字通知");
    }
}
