package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * The filesystem hands. Reads are free, writes are gated, and nothing may be written that was not first
 * read — the single rule that keeps a model from "fixing" code it has only imagined.
 *
 * <p>Editing is patch-shaped ({@code old_text} → {@code new_text}) rather than whole-file replacement
 * wherever possible, with a line-level fallback that tolerates indentation drift. An ambiguous match is
 * an error, never a guess: picking the first of several matches is how a model silently edits the
 * wrong function.
 */
public final class FsTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> NOISE = Set.of(
        ".git", "node_modules", "target", "dist", "build", ".idea", ".gradle", "__pycache__", ".venv");
    private static final int READ_CHARS = 16_000;
    private static final int LIST_ENTRIES = 400;

    private final Workspace workspace;

    public FsTools(Workspace workspace) { this.workspace = workspace; }

    public void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("list_dir")
                .description("列出工作区里的一个目录。目录名以 / 结尾；依赖与构建目录默认隐藏。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("path", "string", "工作区相对路径，留空表示根目录"),
                    ToolSpec.Param.optional("depth", "integer", "递归层数，1 到 3，默认 1"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::listDir)
                .build())
            .add(ToolSpec.of("read_file")
                .description("读取工作区内的文本文件，返回带行号的内容。写文件前必须先读它。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("path", "string", "工作区相对路径"),
                    ToolSpec.Param.optional("from", "integer", "起始行号，从 1 开始"),
                    ToolSpec.Param.optional("to", "integer", "结束行号，含"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::readFile)
                .build())
            .add(ToolSpec.of("write_file")
                .description("整体写入或新建一个文本文件。文件已存在时必须先完整读过它。优先用 edit_file 做局部修改。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("path", "string", "工作区相对路径"),
                    ToolSpec.Param.required("content", "string", "完整的新内容"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::writeFile)
                .build())
            .add(ToolSpec.of("edit_file")
                .description("把文件里的一段原文替换成新内容。原文必须在文件中唯一出现。适合改几行代码，不要用 write_file 重写整个文件。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("path", "string", "工作区相对路径"),
                    ToolSpec.Param.required("old_text", "string", "要被替换的原文，需唯一匹配"),
                    ToolSpec.Param.required("new_text", "string", "替换后的内容，空字符串表示删除这段"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::editFile)
                .build())
            .add(ToolSpec.of("delete_file")
                .description("把文件移入回收区（不是真正删除，可从工作区外的回收目录找回）。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("path", "string", "工作区相对路径"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::deleteFile)
                .build());
    }

    // ---- Tools -----------------------------------------------------------------------------------

    private String listDir(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        int depth = Math.max(1, Math.min(3, integer(args, "depth", 1)));
        String raw = text(args, "path", "");
        // A blank path means the workspace root itself, which the fence would otherwise reject.
        Path dir = raw.isBlank() ? workspace.root() : workspace.resolve(raw, false);
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException("不是文件夹: " + workspace.display(dir));
        var out = new ArrayList<String>();
        walk(dir, depth, "", out);
        if (out.isEmpty()) return "(空文件夹)";
        var result = new StringBuilder();
        for (int i = 0; i < out.size() && i < LIST_ENTRIES; i++) result.append(out.get(i)).append('\n');
        if (out.size() > LIST_ENTRIES) result.append("…(共 ").append(out.size()).append(" 项，已截断)\n");
        return result.toString();
    }

    private void walk(Path dir, int depth, String prefix, List<String> out) throws IOException {
        try (var entries = Files.list(dir)) {
            for (Path path : (Iterable<Path>) entries.sorted()::iterator) {
                String name = path.getFileName().toString();
                if (Files.isDirectory(path)) {
                    if (NOISE.contains(name) || name.startsWith(".")) continue;
                    out.add(prefix + name + "/");
                    if (depth > 1) walk(path, depth - 1, prefix + name + "/", out);
                } else {
                    long size = 0;
                    try { size = Files.size(path); } catch (IOException ignored) { }
                    out.add(prefix + name + "  (" + size + " B)");
                }
            }
        }
    }

    private String readFile(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        Path file = workspace.resolve(text(args, "path", ""), false);
        var read = workspace.read(file);
        // A leading BOM is not content the model should spend attention on; note it instead.
        var lines = read.lineList();
        boolean bom = !lines.isEmpty() && lines.get(0).startsWith("\uFEFF");
        if (bom) {
            var stripped = new ArrayList<>(lines);
            stripped.set(0, stripped.get(0).substring(1));
            lines = stripped;
        }
        int from = Math.max(1, integer(args, "from", 1));
        int to = Math.min(lines.size(), integer(args, "to", Integer.MAX_VALUE));
        if (from > to) throw new IllegalArgumentException("行号区间无效：from=" + from + " to=" + to);
        if (from == 1 && to >= lines.size()) workspace.markFullyRead(file);

        var out = new StringBuilder();
        for (int n = from; n <= to; n++) {
            String line = n + "| " + lines.get(n - 1) + "\n";
            if (out.length() + line.length() > READ_CHARS) {
                out.append("…(已截断，从第 ").append(n).append(" 行继续读)\n");
                break;
            }
            out.append(line);
        }
        if (out.isEmpty()) return "(空文件或不存在的行号区间)";
        if (bom) out.append("（文件带 UTF-8 BOM，已从显示中略去；编辑时按上面的内容匹配即可）\n");
        return out.toString();
    }

    private String writeFile(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        Path file = workspace.resolve(text(args, "path", ""), true);
        String content = text(args, "content", "");
        boolean exists = Files.isRegularFile(file);
        if (exists) {
            if (!workspace.wasFullyRead(file))
                throw new IllegalStateException("拒绝覆盖未读完的文件：" + workspace.display(file)
                    + "。请先用 read_file 读完整个文件，或改用 edit_file 做局部修改。");
            if (!workspace.hasFreshRead(file))
                throw new IllegalStateException("文件在读取之后已被改动：" + workspace.display(file)
                    + "。请重新 read_file 后再写。");
        }
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        workspace.read(file);
        workspace.markFullyRead(file);
        return "已写入 " + workspace.display(file) + "（" + content.length() + " 字符，"
            + (exists ? "覆盖" : "新建") + "）";
    }

    private String editFile(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        Path file = workspace.resolve(text(args, "path", ""), true);
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("不是文件: " + workspace.display(file));
        String oldText = text(args, "old_text", "");
        String newText = text(args, "new_text", "");
        if (oldText.isEmpty()) throw new IllegalArgumentException("old_text 不能为空；要新建文件请用 write_file");
        if (oldText.equals(newText)) throw new IllegalArgumentException("old_text 与 new_text 相同，没有变化");
        if (!workspace.wasRead(file))
            throw new IllegalArgumentException("请先 read_file 读取 " + workspace.display(file) + " 再修改");
        if (!workspace.hasFreshRead(file))
            throw new IllegalStateException("文件在读取之后已被改动：" + workspace.display(file)
                + "。请重新 read_file 后再改。");

        String content = Files.readString(file, StandardCharsets.UTF_8);
        var exact = occurrences(content, oldText);
        if (exact.size() > 1)
            throw new IllegalArgumentException("old_text 在文件中出现了 " + exact.size()
                + " 次（行 " + lineNumbers(content, exact) + "），不唯一，无法确定要改哪一处。请附上更多上下文。");
        if (exact.size() == 1) {
            String updated = content.substring(0, exact.get(0)) + newText + content.substring(exact.get(0) + oldText.length());
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            workspace.read(file);
            int line = linesBefore(content, exact.get(0));
            return "已修改 " + workspace.display(file) + " 第 " + line + " 行附近（精确匹配，"
                + oldText.length() + "→" + newText.length() + " 字符）";
        }

        var fuzzy = fuzzyReplace(content, oldText, newText);
        if (fuzzy == null)
            throw new IllegalArgumentException("在 " + workspace.display(file)
                + " 里找不到这段原文。请重新 read_file 确认实际内容（注意缩进与换行）。");
        Files.writeString(file, fuzzy.content(), StandardCharsets.UTF_8);
        workspace.read(file);
        return "已修改 " + workspace.display(file) + " 第 " + fuzzy.startLine()
            + " 行附近（忽略缩进差异匹配）";
    }

    private String deleteFile(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        Path file = workspace.resolve(text(args, "path", ""), true);
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("不是文件: " + workspace.display(file));
        String shown = workspace.display(file);
        Path moved = workspace.quarantine(file);
        return "已把 " + shown + " 移入回收目录（" + moved.toAbsolutePath() + "）";
    }

    // ---- Matching --------------------------------------------------------------------------------

    public static List<Integer> occurrences(String haystack, String needle) {
        var hits = new ArrayList<Integer>();
        for (int index = haystack.indexOf(needle); index >= 0; index = haystack.indexOf(needle, index + 1)) {
            hits.add(index);
            if (hits.size() > 32) break;
        }
        return hits;
    }

    private static String lineNumbers(String content, List<Integer> offsets) {
        var numbers = new ArrayList<String>();
        for (int offset : offsets) numbers.add(String.valueOf(linesBefore(content, offset)));
        return String.join(",", numbers);
    }

    private static int linesBefore(String content, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < content.length(); i++) if (content.charAt(i) == '\n') line++;
        return line;
    }

    public record Fuzzy(String content, int startLine) { }

    /**
     * Line-level match that ignores leading/trailing whitespace per line, so a patch written from a
     * differently indented copy of the file still lands. Requires a unique window; ambiguity is a miss.
     */
    public static Fuzzy fuzzyReplace(String content, String oldText, String newText) {
        var lines = content.isEmpty() ? List.<String>of() : List.of(content.split("\n", -1));
        var needle = List.of(oldText.split("\n", -1));
        var hits = new ArrayList<Integer>();
        for (int start = 0; start + needle.size() <= lines.size(); start++) {
            boolean matches = true;
            for (int i = 0; i < needle.size(); i++) {
                if (!lines.get(start + i).strip().equals(needle.get(i).strip())) { matches = false; break; }
            }
            if (matches) hits.add(start);
        }
        if (hits.size() != 1) return null;
        int start = hits.get(0);
        var out = new ArrayList<String>(lines.size() - needle.size() + 8);
        out.addAll(lines.subList(0, start));
        out.addAll(List.of(newText.split("\n", -1)));
        out.addAll(lines.subList(start + needle.size(), lines.size()));
        return new Fuzzy(String.join("\n", out), start + 1);
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }

    private static int integer(JsonNode args, String name, int fallback) {
        var node = args == null ? null : args.get(name);
        if (node == null || node.isNull()) return fallback;
        return node.isNumber() ? node.asInt() : parseOr(node.asText(""), fallback);
    }

    private static int parseOr(String value, int fallback) {
        try { return Integer.parseInt(value.strip()); } catch (NumberFormatException notANumber) { return fallback; }
    }
}
