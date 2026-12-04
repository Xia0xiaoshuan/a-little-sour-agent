package life.spf.tools;

import life.spf.JavaSymbols;
import life.spf.SourceLookup;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;

/**
 * Code navigation inside the workspace: literal text search and Java declaration lookup.
 *
 * <p>Both are read-only and both are cheap, so they are AUTO — this is the pair the agent should use
 * before it ever opens files, because "where is X defined" costs a line instead of a thousand.
 */
public final class CodeTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Workspace workspace;
    private final JavaSymbols symbols;

    public CodeTools(Workspace workspace, JavaSymbols symbols) {
        this.workspace = workspace;
        this.symbols = symbols;
    }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("locate")
                .description("在工作区源码和文档里按字面量搜索文本，返回最多 100 条 文件:行号。"
                    + "适合找某个函数名、配置项、报错信息出现在哪里。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("text", "string", "要搜索的文本，1–120 字符"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::locate)
                .build())
            .add(ToolSpec.of("symbol")
                .description("查找 Java 类型或方法的声明位置（按名称精确匹配），返回文件、行号、类型和文件摘要。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("name", "string", "类名或方法名"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::symbol)
                .build());
    }

    private String locate(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String term = args.path("text").asText("");
        if (term.isBlank()) throw new IllegalArgumentException("需要搜索文本");
        var hits = SourceLookup.find(workspace.root(), term);
        if (hits.isEmpty()) return "没有找到「" + term + "」。";
        return String.join("\n", hits);
    }

    private String symbol(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String name = args.path("name").asText("");
        if (name.isBlank()) throw new IllegalArgumentException("需要类名或方法名");
        var hits = symbols.lookup(workspace.root(), name);
        if (hits.isEmpty()) return "没有找到声明「" + name + "」。";
        var out = new StringBuilder();
        for (var hit : hits)
            out.append(hit.file()).append(':').append(hit.line()).append(' ')
               .append(hit.kind()).append(' ').append(hit.name()).append('\n');
        return out.toString().stripTrailing();
    }

    /** Exposed for callers that build a registry without a Java index. */
    public static ToolRegistry withoutSymbols(Workspace workspace) {
        var registry = new ToolRegistry();
        registry.add(ToolSpec.of("locate")
            .description("在工作区源码和文档里按字面量搜索文本，返回最多 100 条 文件:行号。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("text", "string", "要搜索的文本"))))
            .risk(ToolSpec.Risk.AUTO)
            .handler(arguments -> {
                String term = JSON.readTree(arguments).path("text").asText("");
                var hits = SourceLookup.find(workspace.root(), term);
                return hits.isEmpty() ? "没有找到「" + term + "」。" : String.join("\n", hits);
            })
            .build());
        return registry;
    }

    /** The project root the tools operate in, for reporting. */
    public Path root() { return workspace.root(); }
}
