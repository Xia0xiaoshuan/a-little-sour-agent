package life.spf.plugins.coursework;

import life.spf.agent.ToolSpec;
import life.spf.ext.Extension;
import life.spf.ext.ExtensionContext;
import life.spf.ext.Facts;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

/** Read-only view of the project's synced Chaoxing assignments. */
public final class CourseworkExtension implements Extension {
    private static final int MAX_LINES = 60;
    private static final DateTimeFormatter WHEN =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private final ObjectMapper json = new ObjectMapper();

    private record Assignment(String courseId, String workId, String course, String title, String due,
                              String instructions, boolean done) {}
    private record Entry(String subject, Assignment assignment) {}

    @Override public String id() { return "coursework"; }

    @Override public String name() { return "学习通"; }

    @Override public void start(ExtensionContext context) {
        var facts = context.facts();
        context.registry()
            .add(ToolSpec.of("coursework_list")
                .description("列出本地记录里的学习通作业（不联网、不改平台上的任何东西）。"
                    + "能看到课程、标题、截止时间、是否已交、是否已有草稿。"
                    + "想知道「还有哪些作业没交」就用它，比翻网页快。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("pending_only", "boolean",
                        "只看没交的，默认 true；想连已交的一起看就传 false"),
                    ToolSpec.Param.optional("course", "string",
                        "只看某门课，填课程名的一部分即可"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> listCoursework(facts, arguments))
                .build());
    }

    private String listCoursework(Facts facts, String argumentsJson) throws Exception {
        var args = json.readTree(argumentsJson);
        boolean pendingOnly = args.path("pending_only").asBoolean(true);
        String course = args.path("course").asText("").strip();

        // These assignments are still written by the built-in sync and draft endpoints.
        var entries = new ArrayList<Entry>();
        var drafts = new HashSet<String>();
        for (var fact : facts.recallEntries("")) {
            if (fact.kind().equals("course-assignment")) {
                entries.add(new Entry(fact.subject(), json.readValue(fact.body(), Assignment.class)));
            }
            if (fact.subject().startsWith("draft/") && !fact.body().isBlank()) {
                drafts.add(fact.subject());
            }
        }
        entries.sort(Comparator.comparing(entry -> entry.assignment().due().isEmpty()
            ? Instant.MAX : Instant.parse(entry.assignment().due())));
        var lines = new ArrayList<String>();
        int pending = 0;
        int withoutDue = 0;
        for (var entry : entries) {
            var assignment = entry.assignment();
            if (pendingOnly && assignment.done()) continue;
            if (!course.isEmpty() && !assignment.course().contains(course)) continue;
            if (!assignment.done()) pending++;
            if (assignment.due().isEmpty()) withoutDue++;
            var line = new StringBuilder();
            line.append(assignment.done() ? "已交  " : "未交  ");
            line.append(assignment.course()).append(" — ").append(assignment.title());
            if (!assignment.due().isEmpty()) line.append("  截止 ").append(shortDue(assignment.due()));
            if (drafts.contains("draft/" + entry.subject())) {
                line.append("  （已有草稿）");
            }
            lines.add(line.toString());
            if (lines.size() >= MAX_LINES) {
                lines.add("…还有更多，先收窄条件再看");
                break;
            }
        }
        if (lines.isEmpty())
            return pendingOnly
                ? "本地记录里没有未交的作业。\n"
                    + "如果这个结果和你在学习通上看到的不一致，说明本地还没同步过："
                    + "跑一次 tools/Sync-Coursework.ps1 -Port <工作台端口>（它会先扫描再导入），"
                    + "或者在「学习通」页面手动同步一次。"
                : "本地记录里还没有作业。先同步一次："
                    + "tools/Sync-Coursework.ps1 -Port <工作台端口>。";
        var out = new StringBuilder();
        out.append("共 ").append(lines.size()).append(" 条");
        if (pendingOnly) out.append("，其中未交 ").append(pending).append(" 条");
        out.append("：\n");
        for (var line : lines) out.append("  ").append(line).append('\n');
        if (withoutDue > 0)
            out.append("（其中 ").append(withoutDue).append(" 条没有截止时间：")
               .append("学习通的作业列表和详情页都不公布这个字段，不是没读到。")
               .append("要判断紧急程度得去平台上看。）\n");
        out.append("（这是本地记录的镜像，平台上的真实状态以学习通页面为准。）");
        return out.toString();
    }

    private static String shortDue(String due) {
        try {
            return WHEN.format(Instant.parse(due));
        } catch (Exception unparsable) {
            return due;
        }
    }
}
