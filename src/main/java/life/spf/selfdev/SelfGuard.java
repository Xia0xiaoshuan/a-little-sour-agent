package life.spf.selfdev;

import java.util.List;
import java.util.Locale;

/**
 * 智能体可以动哪里、不许动哪里。
 *
 * <p>规则只有一条，而且是<b>白名单</b>：<b>本体一律只读，只允许往加装区里加东西。</b>
 *
 * <p>为什么必须这样定。这个系统所有的安全属性都写在它自己的源码里：
 * 能改 {@code Gate} 的智能体可以给自己放宽风险分级，能改 {@code SelfGuard} 的可以把护栏全拆了，
 * 能改 {@code ToolSpec} 的可以把删库操作伪装成只读。上一版是黑名单（列了十类不许改），
 * 黑名单的问题在于"没想到的路径默认放行"——新加一个文件，护栏就不认识了。
 *
 * <p>白名单反过来：只有 {@link #EXTENSIONS} 里的路径能写，其余全拒。这样最坏的情况也只是
 * "加了一个不好用的工作流"，不可能出现"本体被改坏、系统起不来"。用户的原话是
 * <b>不能出现改了就不能用了的情况</b>，这条规则就是那句话的代码化。
 *
 * <p>本体要改怎么办？人工改，或者把它做成加装：加一个工作流、加一个扩展。
 * 这是有意的摩擦——改本体的代价本来就应该由人来承担。
 */
public final class SelfGuard {

    /** 加装区：智能体唯一可写的两个目录。 */
    private static final List<String> EXTENSIONS = List.of("workflows/", "extensions/");

    /** 即使在加装区里也永远不许碰的东西。 */
    private static final List<Rule> NEVER = List.of(
        new Rule("/.git/", "版本库元数据不得由智能体改写"),
        new Rule("/.lifetwin/", "这是运行时数据与审计目录，不是源码"),
        new Rule("../", "不许用 ../ 跳出项目目录")
    );

    private record Rule(String fragment, String reason) { }

    private SelfGuard() { }

    /** 规范化成小写、正斜杠、去掉开头的 ./ 与 /。 */
    static String normalize(String relativePath) {
        if (relativePath == null) return "";
        String text = relativePath.replace('\\', '/').trim();
        while (text.startsWith("./")) text = text.substring(2);
        while (text.startsWith("/")) text = text.substring(1);
        return text.toLowerCase(Locale.ROOT);
    }

    /** 是否落在加装区里。 */
    public static boolean isExtension(String relativePath) {
        String normalized = normalize(relativePath);
        if (normalized.isEmpty()) return false;
        for (var prefix : EXTENSIONS)
            if (normalized.startsWith(prefix)) return true;
        return false;
    }

    /**
     * 这个路径能不能由智能体写。返回 {@code null} 表示可以，否则返回给用户看的原因。
     *
     * <p>原因必须是可执行的：告诉它"不许"没有意义，要告诉它"那该怎么做"。
     */
    public static String blockReason(String relativePath) {
        String normalized = normalize(relativePath);
        if (normalized.isEmpty()) return "路径为空";
        for (var rule : NEVER)
            if (("/" + normalized).contains(rule.fragment())) return rule.reason();
        if (isExtension(normalized)) return null;
        return "这是本体文件，智能体不能改。要加能力请做成加装："
            + "在 workflows/ 下加一个工作流，或在 extensions/ 下加一个扩展。";
    }

    /** 兼容旧调用点：true 表示这次写入被拒绝。 */
    public static boolean isProtected(String relativePath) {
        return blockReason(relativePath) != null;
    }

    /** 旧方法名保留，语义已翻转为"不许写的原因"。 */
    public static String reasonFor(String relativePath) {
        return blockReason(relativePath);
    }

    public static List<String> extensions() {
        return EXTENSIONS.stream().map(prefix -> prefix + " — 加装区，可以往里加").toList();
    }

    public static List<String> never() {
        return NEVER.stream().map(rule -> rule.fragment() + " — " + rule.reason()).toList();
    }

    /** 给用户和智能体看的一句话规则。 */
    public static List<String> rules() {
        var out = new java.util.ArrayList<String>();
        out.add("本体一律只读：只有 " + String.join("、", EXTENSIONS) + " 可以写");
        out.addAll(extensions());
        out.addAll(never());
        return out;
    }
}
