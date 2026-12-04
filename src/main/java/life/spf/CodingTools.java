package life.spf;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Read-only coding-assist tools for the {@link ActionLoop}. Each tool inspects the project and
 * returns text; none mutate the working tree, so every tool here is {@link ActionLoop.Risk#AUTO}.
 * Write and git tools (CONFIRM tier) build on this same registry and are added separately.
 */
public final class CodingTools {
    private static final Set<String> READABLE = Set.of("java","py","ts","tsx","js","vue","md","html","css","xml","json","yml","yaml","txt","properties");
    private final Path project;
    private final JavaSymbols symbols;

    /** @param store 存储 owner：符号索引和别的东西共用这一条连接与这一把锁 */
    public CodingTools(Path project, life.spf.ext.Store store) throws Exception {
        this.project = project.toRealPath();
        this.symbols = new JavaSymbols(store);
    }

    /** Tool registry to hand to {@link ActionLoop}. Keys are the tool names a plan may reference. */
    public Map<String,ActionLoop.Tool> registry() {
        var map = new LinkedHashMap<String,ActionLoop.Tool>();
        map.put("read-file", this::readFile);
        map.put("locate", this::locate);
        map.put("symbol", this::symbol);
        return map;
    }

    /** Classifies coding tool names. Read-only tools are AUTO; mutating/outbound tools need confirmation or are blocked. */
    public static final ActionLoop.RiskPolicy POLICY = tool -> switch (tool) {
        case "read-file", "locate", "symbol", "run-tests" -> ActionLoop.Risk.AUTO;
        case "write-file", "git-branch", "git-commit" -> ActionLoop.Risk.CONFIRM;
        case "git-push", "delete-file" -> ActionLoop.Risk.FORBIDDEN;
        default -> ActionLoop.Risk.FORBIDDEN;
    };

    /** Read a project file as numbered lines. Argument: a project-relative path, optionally "path:from-to". */
    String readFile(String argument) throws Exception {
        String rel = argument;
        int from = 1, to = Integer.MAX_VALUE;
        int colon = argument.lastIndexOf(':');
        if (colon > 0 && argument.indexOf('-', colon) > 0) {
            String[] span = argument.substring(colon + 1).split("-", 2);
            try {
                from = Integer.parseInt(span[0].trim());
                to = Integer.parseInt(span[1].trim());
                rel = argument.substring(0, colon);
            } catch (NumberFormatException keepWholeFile) {
                from = 1; to = Integer.MAX_VALUE; rel = argument;
            }
        }
        if (from < 1 || to < from) throw new IllegalArgumentException("Invalid line range");
        Path target = resolve(rel);
        if (Files.size(target) > 2_000_000) throw new IllegalArgumentException("File too large to read (>2 MB)");
        var out = new StringBuilder();
        var lines = Files.readAllLines(target, StandardCharsets.UTF_8);
        for (int n = from; n <= Math.min(to, lines.size()); n++) {
            String line = n + "| " + lines.get(n - 1) + "\n";
            if (out.length() + line.length() > 12_000) { out.append("… (truncated)\n"); break; }
            out.append(line);
        }
        return out.isEmpty() ? "(empty or out-of-range selection)" : out.toString();
    }

    /** Find project source/doc lines literally containing the term. Argument: the search term. */
    String locate(String term) throws Exception {
        var hits = SourceLookup.find(project, term);
        return hits.isEmpty() ? "(no matches)" : String.join("\n", hits);
    }

    /** Find Java declarations by name. Argument: a class or method name. */
    String symbol(String name) throws Exception {
        var hits = symbols.lookup(project, name);
        if (hits.isEmpty()) return "(no declarations found)";
        var out = new StringBuilder();
        for (var hit : hits) out.append(hit.file()).append(':').append(hit.line()).append(" ").append(hit.kind()).append(' ').append(hit.name()).append('\n');
        return out.toString();
    }

    private Path resolve(String relative) throws Exception {
        if (relative.isBlank()) throw new IllegalArgumentException("Expected a project-relative file path");
        Path target = project.resolve(relative).normalize();
        if (!target.startsWith(project)) throw new IllegalArgumentException("Path escapes the project directory");
        if (!Files.isRegularFile(target)) throw new IllegalArgumentException("Not a file: " + relative);
        if (!target.toRealPath().startsWith(project)) throw new IllegalArgumentException("Path escapes the project directory");
        return target;
    }
}
