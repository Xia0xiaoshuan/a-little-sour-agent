package life.spf;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import tools.jackson.databind.ObjectMapper;

/**
 * The pluggable workflow layer: a directory of declarative {@link WorkflowSpec} files that each grant
 * the agent one reusable capability. The same format is produced two ways — a human authors a spec
 * file by hand, or the agent exports one from a procedure it mastered on its own — and both install
 * into the engine identically (via {@link ActionLoop#importProcedure}) and replay under the same risk
 * and mastery gates. This is what makes the system a framework that accumulates skills, not a chatbot.
 *
 * <p>Deterministic and model-free. Files live under {@code <project>/workflows/*.json}. Importing a
 * spec never bypasses the risk gate: FORBIDDEN tools stay forbidden no matter what a file claims.
 */
public final class WorkflowLibrary {
    /** A declarative, portable workflow: a named sequence of gated steps with optional params. */
    public record WorkflowSpec(String name, String description, String scenario, Trigger trigger, List<Step> steps) {
        public record Step(String tool, String arguments, String rationale) {}
        /**
         * Optional firing condition. When present, the {@link TriggerEngine} fires this workflow on an
         * observed event whose {@code source} matches and whose text matches {@code pattern}. Named
         * regex groups listed in {@code captures} become {@code {{name}}} replay params. Absent =
         * the workflow is only run on explicit request, never auto-fired.
         */
        public record Trigger(String source, String pattern, List<String> captures) {}
        /** Backward-compatible: spec files/callers without a trigger still construct and parse. */
        public WorkflowSpec(String name, String description, String scenario, List<Step> steps) {
            this(name, description, scenario, null, steps);
        }
    }

    /**
     * 同一份文件里的**树结构**：{@code "nodes"} 数组，一步一个节点（依赖、通过标准、需要的工具）。
     *
     * <p>为什么允许住进工作流文件：这两棵「学习回路」本身就是一件事的做法，工作流只是它跑一次的样子。
     * 分成两个目录会让「步骤」和「结构」两份描述互相漂移，漂移之后没人知道哪一份才算数。
     * 只带 {@code nodes} 不带 {@code steps} 的文件不会出现在 {@code workflow_list} 里
     * ——它不是一串能一次跑完的工具调用，而是一棵要跨轮次推进的树。
     */
    record TreeSpec(String name, String description, int version, List<life.spf.tree.TaskTree.Node> nodes) {}

    private final ActionLoop loop;
    private final Path dir;
    private static final ObjectMapper JSON = new ObjectMapper();

    record Summary(String name, String description, List<String> steps) {}

    /**
     * 读一个工作流文件里声明的树结构；没有这个文件或文件里没有 {@code nodes} 就返回 null。
     *
     * <p>刻意不走 {@link #catalog}：catalog 要求每个规格都有非空 steps（那是「能一次跑完」的定义），
     * 而学习回路只有结构没有步骤序列，走 catalog 会让 {@code tree start homework-loop} 报「没有这个工作流」。
     */
    static TreeSpec treeSpec(Path projectRoot, String name) throws IOException {
        if (name == null) return null;
        for (var spec : treeSpecs(projectRoot)) if (spec.name().equals(name)) return spec;
        return null;
    }

    /** 全部带树结构的规格，按文件名顺序。坏文件跳过并记一条日志，不让它挡住别的树。 */
    static List<TreeSpec> treeSpecs(Path projectRoot) throws IOException {
        Path source = projectRoot.resolve("workflows");
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) return List.of();
        var out = new ArrayList<TreeSpec>();
        for (String file : available(source)) {
            Path path = source.resolve(file);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                var root = JSON.readTree(Files.readString(path));
                var nodes = root.path("nodes");
                if (!nodes.isArray() || nodes.size() == 0) continue;
                var parsed = new ArrayList<life.spf.tree.TaskTree.Node>();
                for (var item : nodes) {
                    var deps = new ArrayList<String>();
                    for (var dep : item.path("deps")) deps.add(dep.asText(""));
                    var capability = new ArrayList<String>();
                    for (var tool : item.path("capability")) capability.add(tool.asText(""));
                    life.spf.tree.TaskTree.Kind kind;
                    try {
                        kind = life.spf.tree.TaskTree.Kind.valueOf(item.path("kind").asText("SEQ"));
                    } catch (IllegalArgumentException unknown) {
                        kind = life.spf.tree.TaskTree.Kind.SEQ;
                    }
                    parsed.add(new life.spf.tree.TaskTree.Node(item.path("id").asText(""),
                        item.path("goal").asText(""), deps, capability, item.path("accept").asText(""), kind));
                }
                String declared = root.path("name").asText("");
                if (declared.isBlank()) declared = file.substring(0, file.length() - ".json".length());
                out.add(new TreeSpec(declared, root.path("description").asText(""),
                    Math.max(1, root.path("version").asInt(1)), List.copyOf(parsed)));
            } catch (Exception bad) {
                System.getLogger(WorkflowLibrary.class.getName())
                    .log(System.Logger.Level.WARNING, "skip bad tree spec " + file + ": " + bad.getMessage());
            }
        }
        return List.copyOf(out);
    }

    public WorkflowLibrary(ActionLoop loop, Path projectRoot) throws IOException {
        this.loop = loop;
        this.dir = projectRoot.resolve("workflows");
        Files.createDirectories(dir);
    }

    /** The workflows directory, so a trigger engine can read each spec to arm it. */
    public Path dir() { return dir; }

    private Path file(String name) {
        String safe = name.replaceAll("[^\\w.-]", "_");
        if (safe.isBlank() || safe.length() > 120) throw new IllegalArgumentException("Bad workflow name");
        return dir.resolve(safe + ".json");
    }

    /** List the spec files available to drop in / already present. */
    public List<String> available() throws IOException {
        return available(dir);
    }

    private static List<String> available(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            var out = new ArrayList<String>();
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".json")).sorted()::iterator)
                out.add(p.getFileName().toString());
            return out;
        }
    }

    public WorkflowSpec read(Path specFile) throws IOException {
        return readSpec(specFile);
    }

    private static WorkflowSpec readSpec(Path specFile) throws IOException {
        return JSON.readValue(Files.readString(specFile), WorkflowSpec.class);
    }

    static List<Summary> catalog(Path projectRoot) throws IOException {
        Path dir = projectRoot.resolve("workflows");
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();

        var summaries = new ArrayList<Summary>();
        for (String name : available(dir)) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                var spec = readSpec(file);
                if (spec == null || spec.name() == null || spec.name().isBlank()
                        || spec.steps() == null || spec.steps().isEmpty()) continue;
                var steps = spec.steps().stream()
                    .filter(Objects::nonNull).map(WorkflowSpec.Step::tool)
                    .filter(tool -> tool != null && !tool.isBlank()).toList();
                if (steps.size() != spec.steps().size()) continue;
                summaries.add(new Summary(spec.name(), Objects.requireNonNullElse(spec.description(), ""), steps));
            } catch (IOException | tools.jackson.core.JacksonException bad) {
                System.getLogger(WorkflowLibrary.class.getName())
                    .log(System.Logger.Level.WARNING, "skip bad workflow spec " + name);
            }
        }
        return summaries;
    }

    /** Export a captured/mastered procedure to a portable, human-readable spec file. Returns its path. */
    public Path export(Path project, String procedureName, String description) throws Exception {
        var steps = loop.procedureSteps(project, procedureName);
        if (steps.isEmpty()) throw new IllegalArgumentException("No such captured workflow: " + procedureName);
        String scenario = steps.stream().map(ActionLoop.ProcedureStep::scenario)
            .filter(Objects::nonNull).findFirst().orElse(null);
        var specSteps = steps.stream()
            .map(s -> new WorkflowSpec.Step(s.tool(), s.arguments(), s.rationale())).toList();
        var spec = new WorkflowSpec(procedureName, description == null ? procedureName : description, scenario, specSteps);
        Path out = file(procedureName);
        Files.writeString(out, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(spec));
        return out;
    }

    /** Install one spec into the engine so it can be replayed. Returns the installed workflow name. */
    public String install(Path project, WorkflowSpec spec) throws Exception {
        if (spec == null || spec.name() == null || spec.name().isBlank()) throw new IllegalArgumentException("Spec needs a name");
        if (spec.steps() == null || spec.steps().isEmpty()) throw new IllegalArgumentException("Spec needs steps");
        var steps = spec.steps().stream()
            .map(s -> new ActionLoop.ProcedureStep(s.tool(), s.arguments(), s.rationale(), spec.scenario())).toList();
        loop.importProcedure(project, spec.name(), steps);
        return spec.name();
    }

    /** Load every spec file in the directory into the engine. Returns the names installed. */
    public List<String> installAll(Path project) throws Exception {
        var names = new ArrayList<String>();
        for (String f : available()) {
            try { names.add(install(project, read(dir.resolve(f)))); }
            catch (Exception bad) {
                System.getLogger(WorkflowLibrary.class.getName())
                    .log(System.Logger.Level.WARNING, "skip bad workflow spec " + f + ": " + bad.getMessage());
            }
        }
        return names;
    }
}
