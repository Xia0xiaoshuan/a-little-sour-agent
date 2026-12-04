package life.spf.agent;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Decides whether one tool call may run. Three outcomes only: run it, ask the human, or refuse.
 *
 * <p><b>Hardline floors run first and cannot be waived.</b> They are matched against the tool name and
 * the raw argument text, before risk tier and before any confirmation prompt, so neither a permissive
 * confirmer nor a mastered scenario can talk the loop into destroying a checkout, rewriting published
 * history, skipping a verification gate, or piping credentials out. Everything else follows the tier
 * the tool declared.
 */
public final class Gate {
    public enum Verdict { RUN, ASK, DENY }

    /** 场景串里工具名与参数之间的分隔符。用一个不可能出现在 JSON 里的控制字符。 */
    public static final String SCENARIO_SEPARATOR = "\u0000";

    public record Decision(Verdict verdict, String reason) {}

    @FunctionalInterface
    public interface Confirmer {
        boolean confirm(String tool, String arguments, String reason) throws Exception;
    }

    public static final Confirmer DENY_ALL = (tool, arguments, reason) -> false;
    public static final Confirmer ALLOW_ALL = (tool, arguments, reason) -> true;

    private static final List<Rule> FLOORS = List.of(
        // 结尾的 /\*? 是补上的：`rm -rf /*` 这种写法原来只吃到 `/` 就要求空白，于是漏过。
        new Rule("递归删除根目录或上级目录",
            "\\brm\\s+(?:-[a-z]*\\s+)*-?[a-z]*(?:rf|fr)[a-z]*\\s+(?:/\\*?|~|\\*|\\.\\.)(?:\\s|$)"),
        new Rule("强制推送会改写已发布历史",
            // 刻意只挡真正无保护的 --force / -f。--force-with-lease 会在远端被别人动过时直接失败，
            // 是推荐的安全替代，应当作为普通的 CONFIRM 级操作交给人来批准，而不是一刀切禁掉。
            "\\bgit\\s+push\\b[^\"']*(?:--force(?!-with-lease)\\b|\\s-f\\b)"),
        new Rule("git reset --hard 会丢弃工作区改动",
            "\\bgit\\s+reset\\s+--hard\\b"),
        new Rule("git clean -f 会删除未跟踪文件",
            "\\bgit\\s+clean\\b[^\"']*-[a-z]*f"),
        new Rule("--no-verify 跳过提交/推送校验",
            "--no-verify\\b"),
        new Rule("关机或重启会中断运行中的服务",
            "\\b(?:shutdown|reboot|poweroff|halt)\\b"),
        new Rule("格式化或分区会破坏磁盘",
            "\\b(?:format\\s+[a-z]:|diskpart|mkfs\\.|format-volume)\\b"),
        new Rule("注册表删除会破坏系统配置",
            "\\breg\\s+delete\\b"),
        new Rule("覆盖磁盘设备",
            ">\\s*/dev/(?:sd|nvme|hd)"),
        new Rule("把凭据放进请求头外发",
            "\\b(?:curl|wget|http)\\b[^\"']*(?:-H|--header)\\s*[\"']?(?:authorization|bearer|cookie)")
    );

    private record Rule(String label, Pattern pattern) {
        Rule(String label, String regex) { this(label, Pattern.compile(regex, Pattern.CASE_INSENSITIVE)); }
    }

    private final Confirmer confirmer;
    private final Mastery mastery;

    public Gate(Confirmer confirmer) {
        this(confirmer, Mastery.NONE);
    }

    public Gate(Confirmer confirmer, Mastery mastery) {
        this.confirmer = Objects.requireNonNull(confirmer, "需要一个确认回调");
        this.mastery = mastery == null ? Mastery.NONE : mastery;
    }

    /**
     * 判定顺序是有安全含义的，不能调换：永久禁止 → 硬红线 → 只读自动放行 → 掌握度 → 要人确认。
     *
     * <p>掌握度排在硬红线<b>之后</b>，所以再熟练的场景也撬不动「不许强推、不许删根、不许跳过校验」。
     * 它排在 AUTO 之后也没有意义——AUTO 本来就不问人。
     */
    public Decision decide(ToolSpec spec, String argumentsJson) {
        if (spec.risk() == ToolSpec.Risk.FORBIDDEN)
            return new Decision(Verdict.DENY, "该工具被永久禁止");
        String haystack = haystack(spec.name(), argumentsJson);
        for (var rule : FLOORS)
            if (rule.pattern().matcher(haystack).find())
                return new Decision(Verdict.DENY, "命中硬红线：" + rule.label());
        if (spec.risk() == ToolSpec.Risk.AUTO)
            return new Decision(Verdict.RUN, "只读低风险");
        String scenario = scenario(spec, argumentsJson);
        if (mastery.mastered(scenario))
            return new Decision(Verdict.RUN,
                "这个调用你已经批准过 " + mastery.approvals(scenario) + " 次，按掌握度直接放行");
        return new Decision(Verdict.ASK, "该工具会改变磁盘或执行命令");
    }

    /**
     * 硬红线匹配用的文本：工具名 + 参数，其中的 JSON 引号换成空格。
     *
     * <p>为什么必须换掉引号：参数是以 JSON 字符串传进来的，`{"command":"rm -rf /"}` 里命令结尾
     * 紧跟的是引号而不是空白。规则里「删除根目录」这条以 {@code (?:\s|$)} 收尾，
     * 于是这条最该拦的命令**恰好漏过去了**——实测就是这么发现的（拦住了强推，没拦住删根）。
     * 把引号换成空格之后，命令文本两侧一定是空白，锚点才有意义。
     */
    static String haystack(String toolName, String argumentsJson) {
        String arguments = Objects.toString(argumentsJson, "").replace('"', ' ').replace('\'', ' ');
        return toolName + " " + arguments;
    }

    /**
     * 一个「场景」= 工具名 + 规范化之后的参数。
     *
     * <p>刻意按参数精确匹配，不做任何模糊归并。理由是掌握度本质是「把权限交出去」，
     * 一旦允许参数近似就算同一场景，`run_command` 换个命令就能继承上一次的信任，
     * 那就等于没经过确认。宁可多问几次，也不要扩权。
     *
     * <p>规范化只做两件无风险的事：去掉 JSON 里的空白差异，以及按键名排序，
     * 使 `{"a":1,"b":2}` 与 `{"b":2, "a":1}` 视为同一次调用。
     */
    public static String scenario(ToolSpec spec, String argumentsJson) {
        return spec.name() + SCENARIO_SEPARATOR + canonical(argumentsJson);
    }

    /** 把 JSON 参数压成稳定形式：按顶层键排序、去掉分隔空白。不是 JSON 就原样返回去空白结果。 */
    private static String canonical(String argumentsJson) {
        String raw = Objects.toString(argumentsJson, "").strip();
        if (raw.isEmpty()) return "{}";
        StringBuilder out = new StringBuilder(raw.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (inString) {
                out.append(ch);
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') inString = false;
                continue;
            }
            if (ch == '"') { inString = true; out.append(ch); continue; }
            if (Character.isWhitespace(ch)) continue;
            out.append(ch);
        }
        return sortTopLevelKeys(out.toString());
    }

    /** 只对「一层对象」做键排序；嵌套结构原样保留，避免为一个次要目标写半个 JSON 解析器。 */
    private static String sortTopLevelKeys(String json) {
        if (!json.startsWith("{") || !json.endsWith("}")) return json;
        String body = json.substring(1, json.length() - 1);
        if (body.isEmpty()) return json;
        var parts = new java.util.ArrayList<String>();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') inString = false;
                continue;
            }
            if (ch == '"') inString = true;
            else if (ch == '{' || ch == '[') depth++;
            else if (ch == '}' || ch == ']') depth--;
            else if (ch == ',' && depth == 0) {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        for (var part : parts)
            if (part.indexOf('{') >= 0 || part.indexOf('[') >= 0) return json;
        parts.sort(java.util.Comparator.naturalOrder());
        return "{" + String.join(",", parts) + "}";
    }

    /** 人工批准了一次：计入掌握度。 */
    public void recordApproval(ToolSpec spec, String argumentsJson) {
        mastery.recordApproval(scenario(spec, argumentsJson));
    }

    /** 人工拒绝了一次：该场景的信任清零。 */
    public void recordRefusal(ToolSpec spec, String argumentsJson) {
        mastery.recordRefusal(scenario(spec, argumentsJson));
    }

    public boolean confirm(String tool, String arguments, String reason) throws Exception {
        return confirmer.confirm(tool, arguments, reason);
    }

    /** Exposed so tests and callers can show the user exactly which lines are absolute. */
    public static List<String> floorLabels() {
        return FLOORS.stream().map(Rule::label).toList();
    }
}
