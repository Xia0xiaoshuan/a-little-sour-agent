package life.spf.ext;

/**
 * 凭据检查：拦下看起来像密钥的文本。
 *
 * <p>为什么这是公开的、而不是留在 {@code Memory} 里：渠道插件每发一条消息、每存一份模板，
 * 都要过同一道检查。让插件自己抄一份正则，等于这道闸门每多一个渠道就多一个版本——
 * 到时候只有一处被改，另外几处继续漏。检查逻辑归内核，插件只能调用，不能改写。
 *
 * <p>要点有三条，都是踩过坑之后才明确下来的：
 * <ol>
 *   <li>校验对象常常是序列化后的 JSON，引号是转义形态 {@code \"}，先还原再判断；</li>
 *   <li>取值不能简单地抓「非空白字符」，否则 {@code token=abcd","done":false} 会把后面整段
 *       当成一个 19 字符的密钥；必须按「被引号包起来的值」或「到定界符为止的裸值」分别取；</li>
 *   <li>值太短就放过：安全课作业里大量出现 {@code password = '1'} 这类 SQL 注入样例，
 *       它们不是凭据，真正的口令密钥都比 6 个字符长。</li>
 * </ol>
 */
public final class Credentials {
    private Credentials() { }

    /**
     * 拦下看起来像凭据的文本，避免把密钥写进普通记忆或发到聊天里。
     *
     * <p><b>这个方法只用于「必须在入口拒绝」的场合。</b>凡是写库的路径都应该用
     * {@link #redact} 而不是它：一次误判就把整轮对话打死，代价远大于收益——
     * 实测里智能体读自己的源码（里面就有 password/token 这些正则字面量）就会触发，
     * 结果对话直接中断，用户看到的就是一行红字。
     *
     * @throws IllegalArgumentException 文本里有像凭据的东西
     */
    public static void check(String text) {
        if (looksLike(text)) throw new IllegalArgumentException("Possible credential; redact before saving");
    }

    /** 文本里是否有看起来像凭据的东西。 */
    public static boolean looksLike(String text) {
        if (text == null || text.isEmpty()) return false;
        String normalized = text.replace("\\\"", "\"").replace("\\\\", "\\");
        if (PRIVATE_KEY_BLOCK.matcher(normalized).find() || BEARER.matcher(normalized).find()
            || TOKEN_SHAPE.matcher(normalized).find())
            return true;
        return hasLongCredentialValue(normalized);
    }

    /**
     * 把疑似凭据的<b>值</b>隐去，保留键名与上下文，其余内容一字不动。
     *
     * <p>写库路径一律走这里。它和 {@link #check} 的区别是「降级处理」而不是「拒绝」：
     * 智能体读到一个含口令的配置文件时，仍然应该能继续干活，只是那个值不该被长期保存、
     * 也不该在下一次请求里被当成正文发给模型。
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) return text;
        String out = PRIVATE_KEY_BLOCK.matcher(text).replaceAll("-----BEGIN PRIVATE KEY-----[已隐去]");
        out = BEARER.matcher(out).replaceAll("Bearer [已隐去]");
        out = TOKEN_SHAPE.matcher(out).replaceAll("[已隐去凭据]");
        var matcher = CREDENTIAL_VALUE.matcher(out);
        var cleaned = new StringBuilder(out.length());
        while (matcher.find()) {
            int group = matcher.group(1) != null ? 1 : matcher.group(2) != null ? 2 : 3;
            String value = matcher.group(group);
            String whole = matcher.group();
            int start = matcher.start(group) - matcher.start();
            int end = matcher.end(group) - matcher.start();
            // 只换值本身，键名、引号、后面的逗号都要原样留住，否则 JSON 会被改坏
            String replacement = value != null && value.length() >= MIN_SECRET_LENGTH
                ? whole.substring(0, start) + "[已隐去]" + whole.substring(end)
                : whole;
            matcher.appendReplacement(cleaned, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(cleaned);
        return cleaned.toString();
    }

    private static boolean hasLongCredentialValue(String text) {
        var assignment = CREDENTIAL_VALUE.matcher(text);
        while (assignment.find()) {
            String value = assignment.group(1) != null ? assignment.group(1)
                : assignment.group(2) != null ? assignment.group(2) : assignment.group(3);
            if (value != null && value.length() >= MIN_SECRET_LENGTH) return true;
        }
        return false;
    }

    /** 小于这个长度的值一律当成样例、占位或 SQL 注入演示，不判成凭据。 */
    private static final int MIN_SECRET_LENGTH = 6;

    /**
     * 私钥：头 + 正文（至少 40 个 base64 字符）就够判，不要求结尾标记。
     *
     * <p>两个方向都被实测教训过：
     * <ul>
     *   <li>只判「头」会把正常文本误判——本项目源码里就有一句
     *       {@code "-----BEGIN PRIVATE KEY-----[已隐去]"} 作为替换串，孤立的头被判成私钥之后，
     *       智能体连自己的源码都读不了；</li>
     *   <li>要求「头 + 尾」又会漏掉在报告里被截断粘贴的真实私钥，那同样危险。</li>
     * </ul>
     * 折中的判据是头后面紧跟的正文看起来像 base64。
     */
    private static final java.util.regex.Pattern PRIVATE_KEY_BLOCK = java.util.regex.Pattern
        .compile("-----BEGIN [A-Z ]*PRIVATE KEY-----\\s*\\n?[A-Za-z0-9+/=\\s]{40,}");
    private static final java.util.regex.Pattern BEARER = java.util.regex.Pattern
        .compile("(?i)Bearer\\s+[A-Za-z0-9._-]{10,}");
    private static final java.util.regex.Pattern TOKEN_SHAPE = java.util.regex.Pattern
        .compile("sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}");
    /**
     * 键名后面的值，三种形态择一：双引号包裹、单引号包裹、或到定界符为止的裸值。
     * 裸值不允许包含引号、逗号、分号、大括号、方括号，这样才不会把 JSON 的后续字段吃进来。
     *
     * <p>键名两侧允许出现引号，是因为轨迹和工具参数都是 JSON，真实形态是
     * {@code {"password":"hunter2"}}——不允许引号的话这种最常见的形式反而漏掉了。
     */
    private static final java.util.regex.Pattern CREDENTIAL_VALUE = java.util.regex.Pattern.compile(
        "(?i)[\"']?(?:api[_-]?key|password|passwd|token|secret)[\"']?\\s*[:=]\\s*"
            + "(?:\"([^\"\\n]{0,200})\"|'([^'\\n]{0,200})'|([^\\s\"',;{}\\[\\]]{0,200}))");
}
