package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 学习回路之一：**学习通作业**。它不是又一条自动流水线，而是「workflows/homework-loop.json」
 * 那棵树在磁盘上的执行材料——树负责「轮到哪一步、凭什么算过、崩了从哪接上」，这里只负责每一步
 * 真的动一下手：读待办、起草初稿、看截止、留交付痕迹。
 *
 * <p>三条不变量，都是可以离线证的（见 {@code HomeworkLoopTest}）：
 * <ol>
 *   <li><b>绝不代交。</b>这个类里没有任何一条路径能把作业标成「已交」：{@code done} 只由用户导入或
 *       编辑表单决定；{@link #deliveredText} 是唯一的「留痕」入口，它要求用户亲口给的凭据，
 *       并且明确拒绝「代理自己交的」这种来源。</li>
 *   <li><b>同一份作业、同一个内容版本，只起草一次。</b>幂等键 = 作业身份（课程/作业编号）+
 *       内容版本（题面哈希）。换成「记录版本号」会天天变（每次同步都会 append 一版），
 *       于是同一份作业每扫一遍就重写一次初稿；换成「只按作业身份」又会让改过的题面继续用旧初稿。
 *       内容版本正好是这两者之间唯一的那个点：题面没变就不动，题面变了才重新起草。</li>
 *   <li><b>崩了能接着做，不会重复问模型。</b>每写好一份初稿就立刻原子落盘（先写临时文件再换名），
 *       所以进程在哪一刻被杀，已经写好的那几份都还在；重跑时它们直接命中账本，一个模型调用都不发。</li>
 * </ol>
 *
 * <p>刻意没做的：真去学习通网页上抓作业、真去点「提交」。前者要登录态与浏览器自动化，
 * 后者是学术诚信的红线——这里只碰本地库里用户自己导入的作业，提交永远发生在学习通页面上。
 */
final class HomeworkLoop {
    /** 作业从哪来。生产是本地库里的作业记录（{@link Coursework}），测试给一份假的。 */
    @FunctionalInterface
    interface Reading {
        List<Coursework.Assignment> pending() throws Exception;
    }

    /** 「写一段文字」的端口：只产出文本，不执行动作（和插件那边 {@code compose} 的含义一致）。 */
    @FunctionalInterface
    interface Writer {
        String write(String modelId, String input, String instruction) throws Exception;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 起草初稿时给模型的固定要求：和工作台上那条一致——只写初稿，不编造缺失材料。 */
    private static final String DRAFT_INSTRUCTION =
        "仅依据给定题目完成可编辑作业初稿。题目引用课本页码或图片但缺少内容时，明确列出缺失材料，"
            + "不虚构题干或答案。控制在 1800 中文字以内。";
    /** 初稿长度上限：和学习通那边一条记录的容量对齐。 */
    private static final int MAX_DRAFT = 3900;
    /** 「已交」这句话只可能出自用户本人；代理没有资格把自己写进这一栏。 */
    private static final Set<String> USER_WORDS = Set.of("user", "我", "本人", "local user", "用户");
    private static final DateTimeFormatter WHEN =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final Path dataDir;
    private final Reading reading;
    private final Writer writer;
    private final String defaultModel;
    private final AssignmentClassifier classifier = new AssignmentClassifier();

    HomeworkLoop(Path dataDir, Reading reading, Writer writer, String defaultModel) {
        this.dataDir = dataDir;
        this.reading = reading == null ? List::of : reading;
        this.writer = writer;
        this.defaultModel = defaultModel == null || defaultModel.isBlank() ? "deepseek-v4-flash" : defaultModel;
    }

    void registerInto(ToolRegistry target) {
        target
            .add(ToolSpec.of("homework_scan")
                .description("读本地库里还没交的学习通作业，并按「课程／标题／截止／要不要初稿」归一化。"
                    + "只读本地记录，不联网、不提交任何东西；截止时间平台不公布时写「待确认」，不猜。")
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> scanText())
                .build())
            .add(ToolSpec.of("homework_draft")
                .description("给需要初稿的作业各写一份可编辑初稿，存在本地。绝不代交：不改完成状态、"
                    + "不碰学习通。同一份作业的同一个内容版本只起草一次——重跑时已写好的那份直接沿用，"
                    + "不会再问一次模型。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("only", "string",
                        "只起草这一份，形如 课程编号/作业编号；留空就处理全部"),
                    ToolSpec.Param.optional("model", "string", "用哪个模型写；留空用当前默认"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> {
                    var args = JSON.readTree(arguments);
                    return draftText(args.path("only").asText("").strip(),
                        args.path("model").asText("").strip());
                })
                .build())
            .add(ToolSpec.of("homework_due")
                .description("截止跟踪：把未交作业分成逾期、24 小时内到期、截止未知三类报出来。"
                    + "只读本地记录；要不要提醒、怎么提醒由你决定。")
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> dueText())
                .build())
            .add(ToolSpec.of("homework_delivered")
                .description("记下「你本人已经交了某一项作业」，可以带凭据（提交时间、截图路径、平台回执）。"
                    + "它**不提交任何东西**，只是把你自己说的话留在本地账本里；代理不能替你交，"
                    + "也不能替你声明交过——所以这一条要你确认。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("id", "string", "作业编号，形如 课程编号/作业编号（homework_scan 会给）"),
                    ToolSpec.Param.required("receipt", "string",
                        "你亲口给的凭据：提交时间、截图路径或平台回执；代理不会替你编一个"),
                    ToolSpec.Param.optional("by", "string", "谁交的，默认 user（只能是你本人）"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(4_000)
                .handler(arguments -> {
                    var args = JSON.readTree(arguments);
                    return deliveredText(args.path("id").asText("").strip(),
                        args.path("receipt").asText("").strip(), args.path("by").asText("").strip());
                })
                .build());
    }

    // ---- 读与归一化 ------------------------------------------------------------------------------

    /** 待办作业（按截止时间排，未知截止排最后）。交付留痕里已经记过的那些不在这里重复出现。 */
    private List<Coursework.Assignment> pending() throws Exception {
        var ledger = ledger();
        var out = new ArrayList<Coursework.Assignment>();
        for (var assignment : reading.pending()) {
            if (assignment == null || assignment.done()) continue;
            if (ledger.path("delivered").has(deliveredKey(assignment))) continue;
            out.add(assignment);
        }
        out.sort(Comparator.comparing(a -> due(a).orElse(Instant.MAX)));
        return out;
    }

    String scanText() throws Exception {
        var items = pending();
        var delivered = deliveredCount();
        var out = new StringBuilder();
        if (items.isEmpty()) {
            out.append("本地库里没有未交的学习通作业");
            if (delivered > 0) out.append("（你已经报过 ").append(delivered).append(" 项交了）");
            out.append("。下一步：什么都不用做；有新作业就先用工作台导入学习通列表。");
            return out.toString();
        }
        out.append("待办作业 ").append(items.size()).append(" 项");
        if (delivered > 0) out.append("（另有 ").append(delivered).append(" 项你已报交，不在下面重复）");
        out.append("：\n");
        int index = 0;
        for (var assignment : items) {
            index++;
            out.append(index).append(". ").append(text(assignment.course(), "未命名课程")).append(" ｜ ")
                .append(text(assignment.title(), "未命名作业")).append(" ｜ ")
                .append(dueLabel(assignment)).append(" ｜ ").append(judgment(assignment)).append('\n');
            out.append("   编号 ").append(hwId(assignment))
                .append("   幂等键 ").append(idempotencyKey(assignment)).append('\n');
        }
        out.append("（只读本地库。截止时间学习通不公布，标「待确认」的那些不要当成没事——");
        out.append("去作业页面看一眼真实时间，再回来把截止填上。）");
        return out.toString();
    }

    /** 归一化后的截止：不知道就是「待确认」，绝不替平台猜一个具体时刻。 */
    private static String dueLabel(Coursework.Assignment assignment) {
        if (assignment.due() == null || assignment.due().isBlank()) return "截止待确认";
        return WHEN.format(Instant.parse(assignment.due()));
    }

    /** 要不要初稿：已有初稿 → 说明；不能做 → 写明原因（绝不糊弄一份假答案）；否则 → 需要初稿。 */
    private String judgment(Coursework.Assignment assignment) throws Exception {
        if (ledger().path("drafts").has(idempotencyKey(assignment)))
            return "已有初稿（同内容版本不再重复起草）";
        var verdict = classifier.classify(assignment);
        if (verdict.tier() == AssignmentClassifier.Tier.BLOCKED) return "需要你本人做：" + verdict.reason();
        return "需要初稿";
    }

    // ---- 起草 ------------------------------------------------------------------------------------

    String draftText(String only, String model) throws Exception {
        var items = new ArrayList<Coursework.Assignment>();
        for (var assignment : pending()) {
            if (!only.isBlank() && !hwId(assignment).equals(only)) continue;
            if (ledger().path("drafts").has(idempotencyKey(assignment))) continue;
            if (classifier.classify(assignment).tier() == AssignmentClassifier.Tier.BLOCKED) continue;
            items.add(assignment);
        }
        if (!only.isBlank() && items.isEmpty() && pending().stream().noneMatch(a -> hwId(a).equals(only)))
            throw new IllegalArgumentException("没有这条未交作业：" + only + "。先用 homework_scan 看当前有哪些");

        if (items.isEmpty()) {
            return "没有需要新起草的作业：需要初稿的那些都已经写好了（同内容版本不会重复问模型），"
                + "其余要么需要你本人做，要么你已报交。";
        }
        String chosen = model.isBlank() ? defaultModel : model;
        var done = new ArrayList<String>();
        var failed = new ArrayList<String>();
        for (var assignment : items) {
            try {
                String draft = writer.write(chosen, JSON.writeValueAsString(assignment), DRAFT_INSTRUCTION);
                if (draft == null || draft.isBlank()) throw new IllegalStateException("模型没有给出可用初稿");
                String trimmed = draft.length() > MAX_DRAFT ? draft.substring(0, MAX_DRAFT) : draft;
                rememberDraft(assignment, trimmed, chosen);
                done.add(text(assignment.title(), hwId(assignment)));
            } catch (Exception failure) {
                failed.add(text(assignment.title(), hwId(assignment)) + "（" + describe(failure) + "）");
            }
        }
        var out = new StringBuilder();
        if (!done.isEmpty()) {
            out.append("新写好 ").append(done.size()).append(" 份初稿：").append(String.join("、", done)).append('\n');
            out.append("初稿存在本地账本里（").append(ledgerFile()).append("），作业的完成状态一个字都没改；\n");
            out.append("要不要交、怎么交都在学习通的页面上由你本人完成——这里没有任何提交入口。\n");
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException("有 " + failed.size() + " 份初稿没写成：" + String.join("；", failed)
                + "。已经写好的那些留在盘上，重跑不会再问模型");
        }
        return out.toString().strip();
    }

    // ---- 截止 ------------------------------------------------------------------------------------

    String dueText() throws Exception {
        var now = Instant.now();
        var overdue = new ArrayList<String>();
        var soon = new ArrayList<String>();
        var unknown = new ArrayList<String>();
        var later = new ArrayList<String>();
        for (var assignment : pending()) {
            var when = due(assignment);
            String line = text(assignment.course(), "未命名课程") + " ｜ " + text(assignment.title(), hwId(assignment));
            if (when.isEmpty()) unknown.add(line + "（去作业页面确认时间）");
            else if (when.get().isBefore(now)) overdue.add(line + "（" + WHEN.format(when.get()) + "）");
            else if (Duration.between(now, when.get()).toHours() < 24) soon.add(line + "（" + WHEN.format(when.get()) + "）");
            else later.add(line + "（" + WHEN.format(when.get()) + "）");
        }
        var out = new StringBuilder("截止跟踪（口径：本地库里未交的那些）：\n");
        section(out, "已经逾期", overdue);
        section(out, "24 小时内到期", soon);
        section(out, "截止未知（待确认）", unknown);
        section(out, "还早", later);
        if (overdue.isEmpty() && soon.isEmpty() && unknown.isEmpty() && later.isEmpty())
            out.append("  没有未交作业。\n");
        out.append("提醒只是提醒：发不发、发到哪，由你决定（这一步不会替你联系任何人）。");
        return out.toString();
    }

    private static void section(StringBuilder out, String title, List<String> lines) {
        if (lines.isEmpty()) return;
        out.append("• ").append(title).append("（").append(lines.size()).append(" 项）\n");
        for (String line : lines) out.append("    - ").append(line).append('\n');
    }

    // ---- 交付留痕 --------------------------------------------------------------------------------

    /**
     * 记下「你本人交了某一项作业」。
     *
     * <p>这是「绝不代交」那条不变量在代码里的落点：它只写本地账本，不碰学习通、不改作业的完成状态；
     * 而且必须带上你亲口给的凭据。代理自己交不了，也就没有资格把自己写进这一栏。
     */
    String deliveredText(String id, String receipt, String by) throws Exception {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("需要作业编号（homework_scan 会给，形如 课程编号/作业编号）");
        String who = by == null || by.isBlank() ? "user" : by.strip();
        if (!USER_WORDS.contains(who.toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("交付留痕只记你自己交的作业，收到来源「" + who
                + "」。代理不代交、也不能替你声明交过——「已交」只能由你本人说");
        if (receipt == null || receipt.isBlank())
            throw new IllegalArgumentException("需要你给的凭据（提交时间、截图路径或平台回执）。"
                + "代理不会替你编一个「已提交」");
        var assignment = find(id);
        if (assignment == null)
            throw new IllegalArgumentException("没有这条作业：" + id + "。先用 homework_scan 看当前有哪些");

        var ledger = ledger();
        var key = deliveredKey(assignment);
        var entry = child(child(ledger, "delivered"), key);
        entry.put("receipt", receipt.length() > 500 ? receipt.substring(0, 500) : receipt);
        entry.put("by", "local user");
        entry.put("at", Instant.now().toString());
        entry.put("title", text(assignment.title(), key));
        entry.put("due", assignment.due() == null ? "" : assignment.due());
        saveLedger(ledger);
        return "已记下：" + text(assignment.title(), key) + " 是你自己交的（凭据：" + entry.path("receipt").asText()
            + "）。\n作业的完成状态没有改动——那份记录归你的导入/编辑表单，代理不碰；"
            + "下次 homework_scan 不会再把这一项列进待办。";
    }

    private Coursework.Assignment find(String id) throws Exception {
        for (var assignment : reading.pending()) if (assignment != null && hwId(assignment).equals(id)) return assignment;
        return null;
    }

    private int deliveredCount() throws Exception {
        var delivered = ledger().path("delivered");
        int count = 0;
        for (String name : delivered.propertyNames()) count++;
        return count;
    }

    // ---- 账本（本地、原子、可重放） ----------------------------------------------------------------

    /**
     * 幂等键 = 作业身份 + 内容版本。
     *
     * <p>不含尝试次数、不含任务编号：换一条运行、换一天再跑，同一份作业的同一个内容版本仍然是这个键，
     * 「这份已经起草过」才是可判定的。
     */
    static String idempotencyKey(Coursework.Assignment assignment) {
        return "homework:" + hwId(assignment) + "@v" + contentVersion(assignment);
    }

    /** 作业身份：课程编号 / 作业编号（学习通那边的原始编号）。 */
    static String hwId(Coursework.Assignment assignment) {
        return text(assignment.courseId(), "?") + "/" + text(assignment.workId(), "?");
    }

    /**
     * 内容版本：题面（课程名 + 标题 + 要求）的哈希。
     *
     * <p>为什么不用 {@code Coursework.Entry.version()}：那个版本号每次同步都会 +1，连「重新导入一次、
     * 什么都没改」都算新版本，于是初稿每天被重写一遍。内容版本只在题面真的变了的时候才变。
     */
    static String contentVersion(Coursework.Assignment assignment) {
        String material = text(assignment.course(), "") + '\u0000'
            + text(assignment.title(), "") + '\u0000' + text(assignment.instructions(), "");
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", digest[i]));
            return hex.toString();
        } catch (Exception unavailable) {
            // SHA-256 一定在；真没有也不该让读作业失败，退回一个稳定但更弱的指纹。
            return Integer.toHexString(material.hashCode());
        }
    }

    private static String deliveredKey(Coursework.Assignment assignment) {
        return "homework:" + hwId(assignment);
    }

    private Path ledgerFile() {
        return dataDir.resolve("learning").resolve("homework.json");
    }

    private ObjectNode ledger() {
        Path file = ledgerFile();
        try {
            if (Files.isRegularFile(file)) {
                var node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
                if (node != null && node.isObject()) return (ObjectNode) node;
            }
        } catch (Exception unreadable) {
            // 账本坏了不该让「读待办」整条挂掉：当作还没记过任何东西，下一次写入会把结构重建出来。
        }
        var fresh = JSON.createObjectNode();
        fresh.putObject("drafts");
        fresh.putObject("delivered");
        return fresh;
    }

    private void rememberDraft(Coursework.Assignment assignment, String draft, String model) throws Exception {
        var ledger = ledger();
        var entry = child(child(ledger, "drafts"), idempotencyKey(assignment));
        entry.put("text", draft);
        entry.put("model", model);
        entry.put("at", Instant.now().toString());
        entry.put("title", text(assignment.title(), ""));
        entry.put("course", text(assignment.course(), ""));
        // 一份一份落盘：进程在中途被杀，已经写好的那几份也还在（重跑不会重复问模型）。
        saveLedger(ledger);
    }

    /** 原子替换：先写同目录的临时文件再换名。写到一半被杀掉不会留下半份 JSON。 */
    private void saveLedger(ObjectNode ledger) throws Exception {
        Path file = ledgerFile();
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(ledger),
            StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException noAtomic) {
            // 有的文件系统不支持原子移动：退回普通替换，靠临时文件本身仍然不产生半份内容。
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 某个作业当前版本上的初稿；没有返回空串。给工作台和测试共用。 */
    String draftOf(Coursework.Assignment assignment) {
        return ledger().path("drafts").path(idempotencyKey(assignment)).path("text").asText("");
    }

    private java.util.Optional<Instant> due(Coursework.Assignment assignment) {
        if (assignment.due() == null || assignment.due().isBlank()) return java.util.Optional.empty();
        try {
            return java.util.Optional.of(Instant.parse(assignment.due()));
        } catch (java.time.DateTimeException invalid) {
            return java.util.Optional.empty();
        }
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    /** 取一个子对象，没有就建一个（避免整段代码被 ObjectNode 的取值细节淹掉）。 */
    private static ObjectNode child(ObjectNode parent, String name) {
        var existing = parent.get(name);
        if (existing instanceof ObjectNode object) return object;
        return parent.putObject(name);
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : " " + message);
    }

    /** 只看不写的一次性摘要（命令行/工作台想知道「账本里记了什么」时用得上）。 */
    Map<String, String> ledgerSummary() {
        var out = new LinkedHashMap<String, String>();
        var root = ledger();
        for (String key : root.path("drafts").propertyNames())
            out.put(key, root.path("drafts").path(key).path("title").asText(""));
        for (String key : root.path("delivered").propertyNames())
            out.put(key, "已交：" + root.path("delivered").path(key).path("receipt").asText(""));
        return out;
    }
}
