package life.spf.selfdev;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Exposes self-modification as a tool. Two declarations: one to read the rules, one to submit an edit.
 *
 * <p>The edit tool takes a <em>batch</em> of substitutions on purpose. Compiling and testing after every
 * single line would be slow and would commit half-finished states; one batch is one verified,
 * atomic unit of change.
 */
public final class SelfTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SelfDev selfDev;

    public SelfTools(SelfDev selfDev) { this.selfDev = selfDev; }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("self_rules")
                .description("查看我能改哪里、不能改哪里。规则是白名单：本体一律只读，"
                    + "只有 workflows/ 与 extensions/ 这两个加装区可以写。加装前先看一次。")
                .risk(ToolSpec.Risk.AUTO)
                .handler(arguments -> String.join("\n", SelfGuard.rules()))
                .build())
            .add(ToolSpec.of("self_edit")
                .description("修改我自己的源代码。会依次执行：应用改动 → 编译 → 跑全部测试 → "
                    + "测试通过才提交到独立分支，失败则整体回滚。一次调用可以改多个文件的多处，"
                    + "它们会被当作一个原子改动一起验证。护栏名单里的文件会被拒绝。")
                .parameters(Map.of(
                    "type", "object",
                    "properties", Map.of(
                        "summary", Map.of("type", "string",
                            "description", "一句话说明这次改动要达到什么目的"),
                        "edits", Map.of(
                            "type", "array",
                            "description", "要做的替换，按顺序应用",
                            "items", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                    "path", Map.of("type", "string",
                                        "description", "仓库相对路径，例如 src/main/java/life/spf/Foo.java"),
                                    "old_text", Map.of("type", "string",
                                        "description", "要被替换的原文，必须在文件中唯一出现"),
                                    "new_text", Map.of("type", "string",
                                        "description", "替换后的内容")),
                                "required", List.of("path", "old_text", "new_text")))),
                    "required", List.of("summary", "edits")))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(8_000)
                .handler(this::selfEdit)
                .build());
    }

    private String selfEdit(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        var node = args.path("edits");
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("edits 必须是非空数组");
        var edits = new ArrayList<SelfDev.Edit>();
        for (var item : node) {
            String path = item.path("path").asText("").strip();
            String oldText = item.path("old_text").asText("");
            String newText = item.path("new_text").asText("");
            if (path.isEmpty()) throw new IllegalArgumentException("每处改动都需要 path");
            if (oldText.isEmpty()) throw new IllegalArgumentException("old_text 不能为空：" + path);
            edits.add(new SelfDev.Edit(path, oldText, newText));
        }
        return selfDev.apply(edits, args.path("summary").asText("")).render();
    }
}
