package life.spf;

/**
 * Deterministic per-tool digests for old tool results. Replacing a stale {@code read_file} body with
 * "read 812 lines of src/Foo.java" reclaims most of a bloated window for free, and unlike an LLM
 * summary it is reproducible, instant, and cannot hallucinate.
 *
 * <p>The shape is deliberately tool-aware: a command's exit code and tail matter, a search's hits matter,
 * a whole file dump usually does not. Unknown tools fall back to a head excerpt plus a length.
 */
final class ToolDigest {
    private static final int HEAD = 240;

    private ToolDigest() { }

    static String of(String toolName, String result) {
        String text = result == null ? "" : result;
        if (text.isBlank()) return "[已归档 " + label(toolName) + "] （空结果）";
        String name = label(toolName);
        int lines = text.lines().toArray().length;

        return switch (toolName == null ? "" : toolName) {
            case "read_file" -> "[已归档 read_file] 读取了 " + lines + " 行。开头：\n" + head(text, 200);
            case "list_dir" -> "[已归档 list_dir] 共 " + lines + " 项：\n" + head(text, 300);
            case "web_search" -> "[已归档 web_search] 搜索结果 " + lines + " 行：\n" + head(text, 400);
            case "web_fetch" -> "[已归档 web_fetch] 网页正文 " + text.length() + " 字符。开头：\n" + head(text, 300);
            case "run_command" -> "[已归档 run_command] 命令输出 " + lines + " 行。结尾：\n" + tail(text, 400);
            case "download" -> firstLines(text, 4);
            case "write_file", "edit_file", "delete_file" -> firstLines(text, 3);
            case "locate", "symbol" -> "[已归档 " + toolName + "] " + lines + " 条命中：\n" + head(text, 300);
            default -> "[已归档 " + name + "] 原 " + text.length() + " 字符，共 " + lines + " 行。开头：\n"
                + head(text, HEAD);
        };
    }

    private static String label(String toolName) {
        return toolName == null || toolName.isBlank() ? "工具" : toolName;
    }

    private static String head(String text, int limit) {
        CharSequence first = LifeContext.abbreviate(text, limit);
        return first.toString();
    }

    private static String tail(String text, int limit) {
        var lines = text.lines().toList();
        var builder = new StringBuilder();
        int from = Math.max(0, lines.size() - 6);
        for (int i = from; i < lines.size(); i++) builder.append(lines.get(i)).append('\n');
        return LifeContext.abbreviate(builder.toString(), limit);
    }

    private static String firstLines(String text, int count) {
        var lines = text.lines().limit(count).toList();
        return String.join("\n", lines);
    }
}
