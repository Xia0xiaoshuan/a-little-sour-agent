package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * Pluggable workflows: a JSON file in {@code workflows/} declares an ordered list of tool calls, and the
 * agent can list them, explain why one cannot run here, and execute one.
 *
 * <p>This is deliberately the same vocabulary the agent already uses — a workflow step names a tool and
 * its arguments, nothing more — so a workflow and an ad-hoc turn are not two different worlds. It also
 * means every step passes through the same {@link Gate}: a workflow cannot be a back door around the
 * risk tiering, and a step whose tool the current role lacks is reported instead of silently skipped.
 *
 * <p>A spec may declare {@code "roles": ["coder"]} to restrict itself; absent means "any role".
 */
final class WorkflowTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DIR = "workflows";

    record Step(String tool, String arguments, String rationale, String scenario) { }

    record Spec(String name, String description, String scenario, List<String> roles, List<Step> steps) {
        boolean allowedFor(Role role) { return roles.isEmpty() || roles.contains(role.id()); }
    }

    private final Path projectRoot;
    private final ToolRegistry registry;
    private final Gate gate;
    private final Role role;
    private final List<String> assigned;
    private final java.util.function.Supplier<List<String>> roleIds;

    WorkflowTools(Path projectRoot, ToolRegistry registry, Gate gate, Role role) {
        this(projectRoot, registry, gate, role, List.of("*"), null);
    }

    /**
     * {@code assigned} is this agent's own playbook. {@code "*"} means every spec in the directory, and
     * an empty list means none — the two must stay distinguishable so "don't use workflows" is expressible.
     */
    WorkflowTools(Path projectRoot, ToolRegistry registry, Gate gate, Role role, List<String> assigned) {
        this(projectRoot, registry, gate, role, assigned, null);
    }

    /**
     * {@code roleIds} 让 workflow_create 校验 roles 是否真的存在；传 null 时只用内置角色。
     */
    WorkflowTools(Path projectRoot, ToolRegistry registry, Gate gate, Role role, List<String> assigned,
                  java.util.function.Supplier<List<String>> roleIds) {
        this.projectRoot = projectRoot;
        this.registry = registry;
        this.gate = gate;
        this.role = role;
        this.assigned = assigned == null ? List.of("*") : List.copyOf(assigned);
        this.roleIds = roleIds;
    }

    private boolean assigned(String name) {
        return assigned.contains("*") || assigned.contains(name);
    }

    void registerInto(ToolRegistry target) {
        target
            .add(ToolSpec.of("workflow_list")
                .description("列出项目里可插拔的工作流（workflows/*.json），并说明每个在当前角色下能不能跑、"
                    + "哪一步的工具缺失。"
                    + "工作流是预先定好的一串工具调用，适合反复执行的固定套路。")
                .risk(ToolSpec.Risk.AUTO)
                .handler(arguments -> describe(all()))
                .build())
            .add(ToolSpec.of("workflow_run")
                .description("执行一个具名工作流：按顺序调用它声明的工具。"
                    + "每一步仍然各自过一遍风险门——只读步骤直接跑，会改磁盘或执行命令的步骤仍会先问你，"
                    + "命中硬红线的步骤一律拒绝。所以跑一个只读工作流不会额外打扰你。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("name", "string", "工作流名称，先用 workflow_list 查看"))))
                // 这一步本身不该再要一次确认：真正的闸门在下面每一步的 gate.decide 里。
                // 原来设成 CONFIRM 等于同一个决定问两遍，实测里跑一个纯只读工作流也要先批一次。
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(16_000)
                .handler(this::run)
                .build())
            .add(ToolSpec.of("workflow_versions")
                .description("查看某个工作流的历史版本（每次覆盖前自动备份的那些），"
                    + "不传 name 就列出所有工作流的备份。加装出问题时用它找回上一版。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("name", "string", "工作流 id；留空表示看全部"))))
                .risk(ToolSpec.Risk.AUTO)
                .handler(this::versions)
                .build())
            .add(ToolSpec.of("workflow_rollback")
                .description("把某个工作流回退到它之前的某个备份版本。"
                    + "不传 stamp 就回退到最近一次备份。回退前会先把当前版本也备份一份，所以回退本身也能再撤回。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("name", "string", "要回退的工作流 id"),
                    ToolSpec.Param.optional("stamp", "string",
                        "备份的时间戳，如 20261201-153000；先用 workflow_versions 查看，留空取最近一次"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::rollback)
                .build())
            .add(ToolSpec.of("workflow_create")
                .description("把用户的一个需求固化成一个可重复执行的工作流，写进 workflows/ 里。"
                    + "写完会立即回读校验：工具名必须存在、每一步的参数必须能对应到该工具的参数、"
                    + "角色必须存在，任何一条不满足都会拒绝写入并说明原因。"
                    + "覆盖同名工作流前会把旧版本备份到 extensions/.versions/ 下。"
                    + "先想清楚这个套路会不会重复用；只用一次的临时操作不要做成工作流。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("name", "string",
                        "工作流 id，小写字母/数字/连字符，例如 morning-brief"),
                    ToolSpec.Param.required("description", "string",
                        "一句话说明它做什么、什么时候该用它。用户会看到这句话。"),
                    ToolSpec.Param.required("steps", "array",
                        "按顺序执行的步骤。每项形如 "
                            + "{\"tool\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\"}\","
                            + "\"rationale\":\"为什么要这一步\"}；"
                            + "工具只有一个必填参数时 arguments 可以直接写那个值"),
                    ToolSpec.Param.optional("roles", "string",
                        "限定哪些角色能跑，逗号分隔（如 coder）；留空表示任何角色"),
                    ToolSpec.Param.optional("overwrite", "boolean",
                        "true 才允许覆盖已有同名工作流，默认 false"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(8_000)
                .handler(this::create)
                .build());
    }

    // ---- Tools -----------------------------------------------------------------------------------

    private String describe(List<Spec> specs) {
        var problems = problems();
        if (specs.isEmpty()) {
            if (problems.isEmpty()) return "workflows/ 里还没有工作流。";
            return "workflows/ 里的文件都没能加载：\n" + String.join("\n", problems);
        }
        var out = new StringBuilder("共 " + specs.size() + " 个工作流：\n");
        for (var spec : specs) {
            var missing = spec.steps().stream()
                .map(Step::tool)
                .filter(tool -> !usable(tool))
                .distinct().toList();
            boolean roleBlocked = !spec.allowedFor(role);
            out.append("\n• ").append(spec.name());
            if (roleBlocked) out.append("［限定角色：").append(String.join("/", spec.roles())).append("］");
            else if (!missing.isEmpty()) out.append("［缺少工具：").append(String.join("、", missing)).append("］");
            else out.append("［可运行］");
            String description = spec.description();
            if (description != null && !description.isBlank())
                out.append("\n  ").append(description.replaceAll("\\s+", " ")
                    .substring(0, Math.min(160, description.replaceAll("\\s+", " ").length())));
            out.append("\n  ").append(spec.steps().size()).append(" 步：")
               .append(String.join(" → ", spec.steps().stream().map(Step::tool).toList()));
        }
        if (!problems.isEmpty())
            out.append("\n\n另有 ").append(problems.size()).append(" 个文件加载失败：\n")
               .append(String.join("\n", problems));
        return out.toString();
    }

    private String run(String argumentsJson) throws Exception {
        String name = JSON.readTree(argumentsJson).path("name").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("需要工作流名称，先用 workflow_list 查看");
        var spec = find(name);
        if (!spec.allowedFor(role))
            throw new IllegalArgumentException("工作流「" + name + "」限定角色 "
                + String.join("/", spec.roles()) + "，当前是 " + role.id());
        if (spec.steps().isEmpty()) throw new IllegalArgumentException("工作流「" + name + "」没有步骤");

        var report = new StringBuilder("工作流「" + name + "」执行结果：\n");
        int index = 0;
        for (var step : spec.steps()) {
            index++;
            report.append("\n").append(index).append(". ").append(step.tool());
            if (step.rationale() != null && !step.rationale().isBlank())
                report.append("（").append(step.rationale()).append("）");
            var tool = registry.find(step.tool()).filter(candidate -> role.allows(candidate.name()));
            if (tool.isEmpty()) {
                report.append("\n   ❌ 当前角色没有这个工具，停止执行");
                return report.toString();
            }
            String arguments;
            try {
                arguments = normalize(tool.get(), step.arguments());
            } catch (IllegalArgumentException bad) {
                report.append("\n   ❌ 参数有问题：").append(bad.getMessage());
                return report.toString();
            }
            var decision = gate.decide(tool.get(), arguments);
            if (decision.verdict() == Gate.Verdict.DENY) {
                report.append("\n   ❌ 已拒绝：").append(decision.reason());
                return report.toString();
            }
            if (decision.verdict() == Gate.Verdict.ASK && !gate.confirm(step.tool(), arguments, decision.reason())) {
                report.append("\n   ⏹ 用户拒绝这一步，停止执行");
                return report.toString();
            }
            try {
                String result = tool.get().execute(arguments);
                report.append("\n   ✅ ").append(abbreviate(result, 800));
            } catch (Exception failure) {
                report.append("\n   ❌ 失败：").append(failure.getClass().getSimpleName())
                      .append(failure.getMessage() == null ? "" : " " + firstLine(failure.getMessage()));
                return report.toString();
            }
        }
        report.append("\n\n全部 ").append(index).append(" 步完成。");
        return report.toString();
    }

    // ---- Creating --------------------------------------------------------------------------------

    private static final java.util.regex.Pattern WORKFLOW_ID =
        java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{0,60}");

    /**
     * 把需求固化成工作流文件。写完立刻回读，读不回来就把刚写的删掉。
     *
     * <p>顺序是有意的：先全部校验，再落盘，最后回读确认。任何一步失败都不留半成品——
     * 一个坏的工作流文件在界面上只会安静地消失，用户会以为"我明明让它加了"。
     */
    private String create(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String name = args.path("name").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("需要 name");
        if (!WORKFLOW_ID.matcher(name).matches())
            throw new IllegalArgumentException(
                "name 只能用小写字母、数字和连字符，且以字母或数字开头（收到：" + name + "）");

        String description = args.path("description").asText("").strip();
        if (description.isEmpty())
            throw new IllegalArgumentException("需要 description：一句话说明它做什么、什么时候用");
        if (description.length() > 400)
            throw new IllegalArgumentException("description 太长了，控制在 400 字以内");

        var roles = new ArrayList<String>();
        for (String item : args.path("roles").asText("").split(","))
            if (!item.isBlank()) roles.add(item.strip());
        for (String roleId : roles)
            if (!knownRole(roleId))
                throw new IllegalArgumentException("没有角色「" + roleId + "」，可用："
                    + String.join("、", knownRoles()));

        var stepsNode = args.path("steps");
        if (!stepsNode.isArray() || stepsNode.isEmpty())
            throw new IllegalArgumentException("steps 必须是非空数组");
        if (stepsNode.size() > MAX_STEPS)
            throw new IllegalArgumentException("一个工作流最多 " + MAX_STEPS + " 步，请合并或拆成多个工作流");

        var steps = new ArrayList<Map<String, Object>>(stepsNode.size());
        int index = 0;
        for (var item : stepsNode) {
            index++;
            String toolName = item.path("tool").asText("").strip();
            if (toolName.isEmpty())
                throw new IllegalArgumentException("第 " + index + " 步没有 tool");
            var tool = registry.find(toolName);
            if (tool.isEmpty())
                throw new IllegalArgumentException("第 " + index + " 步的工具「" + toolName
                    + "」不存在。可用工具：" + String.join("、", registry.names()));
            if (!role.allows(toolName))
                throw new IllegalArgumentException("第 " + index + " 步的工具「" + toolName
                    + "」在当前角色 " + role.id() + " 下不可用，换个工具或换角色");
            String rawArguments = item.path("arguments").isTextual()
                ? item.path("arguments").asText("")
                : item.path("arguments").toString();
            String normalized;
            try {
                normalized = normalize(tool.get(), rawArguments);
            } catch (IllegalArgumentException bad) {
                throw new IllegalArgumentException("第 " + index + " 步（" + toolName + "）的参数对不上："
                    + bad.getMessage());
            }
            String rationale = item.path("rationale").asText("").strip();
            if (rationale.isEmpty())
                throw new IllegalArgumentException("第 " + index + " 步需要 rationale：写清为什么要有这一步");
            // 归一之后还要确认必填参数真的在：只靠容错包装会放过 {"wrong_field":"a"} 这种
            var missing = missingRequired(tool.get(), normalized);
            if (!missing.isEmpty())
                throw new IllegalArgumentException("第 " + index + " 步（" + toolName + "）缺少必填参数："
                    + String.join("、", missing) + "。这一步的参数是 " + normalized);
            var step = new java.util.LinkedHashMap<String, Object>();
            step.put("tool", toolName);
            step.put("arguments", normalized);
            step.put("rationale", rationale);
            steps.add(step);
        }

        Path dir = projectRoot.resolve(DIR);
        Files.createDirectories(dir);
        Path target = dir.resolve(name + ".json");
        boolean overwrite = args.path("overwrite").asBoolean(false);
        if (Files.exists(target)) {
            if (!overwrite)
                throw new IllegalArgumentException("已经存在同名工作流「" + name
                    + "」。改名，或明确用 overwrite=true 覆盖（旧版本会被备份）");
            backup(target, name);
        }

        var root = new java.util.LinkedHashMap<String, Object>();
        root.put("name", name);
        root.put("description", description);
        root.put("scenario", name);
        root.put("roles", roles);
        root.put("steps", steps);
        Files.writeString(target, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root),
            java.nio.charset.StandardCharsets.UTF_8);

        // 回读校验：写得进去不等于读得回来
        Spec reloaded;
        try {
            reloaded = read(target);
        } catch (Exception unreadable) {
            Files.deleteIfExists(target);
            throw new IllegalStateException("刚写的工作流读不回来，已删除：" + unreadable.getMessage());
        }
        if (reloaded == null) {
            Files.deleteIfExists(target);
            throw new IllegalStateException("刚写的工作流加载失败，已删除。请检查 JSON 结构");
        }
        if (reloaded.steps().size() != steps.size()) {
            Files.deleteIfExists(target);
            throw new IllegalStateException("回读到的步骤数与写入不一致，已删除");
        }
        var broken = reloaded.steps().stream().map(Step::tool)
            .filter(tool -> !usable(tool)).distinct().toList();
        if (!broken.isEmpty()) {
            Files.deleteIfExists(target);
            throw new IllegalStateException("回读发现这些工具不可用：" + String.join("、", broken) + "，已删除");
        }

        var out = new StringBuilder();
        out.append("已创建并校验通过工作流「").append(name).append("」：").append(description).append('\n');
        out.append("文件：workflows/").append(name).append(".json\n");
        out.append("步骤 ").append(steps.size()).append(" 步：\n");
        for (int i = 0; i < steps.size(); i++)
            out.append("  ").append(i + 1).append(". ")
               .append(steps.get(i).get("tool")).append(" — ")
               .append(steps.get(i).get("rationale")).append('\n');
        if (roles.isEmpty()) out.append("适用角色：任何角色\n");
        else out.append("适用角色：").append(String.join("、", roles)).append('\n');
        out.append("现在可以用 workflow_run 跑它；用户也能在工作台「工作流」页看到它。");
        return out.toString();
    }

    /** 工具声明的必填参数里，归一后的参数缺了哪些。 */
    private static List<String> missingRequired(ToolSpec tool, String normalizedJson) {
        var required = new ArrayList<String>();
        Object declared = tool.parameters().get("required");
        if (declared instanceof List<?> list)
            for (Object key : list) required.add(String.valueOf(key));
        if (required.isEmpty()) return List.of();
        JsonNode parsed;
        try {
            parsed = JSON.readTree(normalizedJson);
        } catch (Exception invalid) {
            return required;
        }
        var missing = new ArrayList<String>();
        for (String key : required)
            if (!parsed.has(key) || parsed.path(key).isNull()) missing.add(key);
        return missing;
    }

    /** 覆盖前备份的存放处。放在加装区内，所以它本身也符合"只许写加装区"。 */
    Path versionsDir() { return projectRoot.resolve("extensions/.versions/workflows"); }

    /** 某个（或全部）工作流的备份，按时间从新到旧。 */
    List<Path> versionsOf(String name) {
        Path dir = versionsDir();
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.filter(path -> path.toString().endsWith(".json"))
                .filter(path -> {
                    if (name == null || name.isBlank()) return true;
                    return path.getFileName().toString().startsWith(name + ".");
                })
                .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                .toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    private String versions(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String name = args.path("name").asText("").strip();
        var found = versionsOf(name);
        if (found.isEmpty())
            return name.isEmpty() ? "还没有任何工作流备份。"
                : "工作流「" + name + "」还没有备份（只在被覆盖过之后才会有）。";
        var out = new StringBuilder("共有 " + found.size() + " 个备份：\n");
        for (var path : found) {
            String file = path.getFileName().toString();
            int cut = file.lastIndexOf('.');
            String stamp = cut < 0 ? file : file.substring(0, cut);
            int firstDot = stamp.indexOf('.');
            String workflow = firstDot < 0 ? stamp : stamp.substring(0, firstDot);
            String when = firstDot < 0 ? "" : stamp.substring(firstDot + 1);
            out.append("  ").append(workflow).append("  时间 ").append(when)
               .append("  ").append(readableSize(path)).append('\n');
        }
        out.append("要回退用 workflow_rollback，指定 name 和 stamp（不指定 stamp 就是最近一次）。");
        return out.toString();
    }

    private String rollback(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String name = args.path("name").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("需要 name");
        String stamp = args.path("stamp").asText("").strip();

        var candidates = versionsOf(name);
        if (candidates.isEmpty())
            throw new IllegalArgumentException("工作流「" + name + "」没有可回退的备份");
        Path chosen = null;
        for (var path : candidates) {
            String file = path.getFileName().toString();
            if (stamp.isEmpty() || file.contains("." + stamp + ".")) { chosen = path; break; }
        }
        if (chosen == null)
            throw new IllegalArgumentException("找不到时间戳为 " + stamp + " 的备份，先用 workflow_versions 看看有哪些");

        Path target = projectRoot.resolve(DIR).resolve(name + ".json");
        Files.createDirectories(target.getParent());
        // 回退前先把当前版本也备份一份：回退错了还能再退回来
        if (Files.exists(target)) backup(target, name);
        String content = Files.readString(chosen);
        // 备份本身必须还能加载，否则等于把一个坏文件写回去
        var probe = read(chosen);
        if (probe == null)
            throw new IllegalStateException("这个备份本身已经读不回来，拒绝回退：" + chosen.getFileName());
        Files.writeString(target, content, java.nio.charset.StandardCharsets.UTF_8);

        return "已把工作流「" + name + "」回退到备份 " + chosen.getFileName()
            + "（" + probe.steps().size() + " 步）。当前版本已先备份，可再次回退。";
    }

    private static String readableSize(Path path) {
        try {
            long size = Files.size(path);
            return size < 1024 ? size + " B" : (size / 1024) + " KB";
        } catch (IOException unreadable) {
            return "?";
        }
    }

    /** 覆盖前把旧文件存一份，这是"加装也留后路"的最小实现。 */
    private void backup(Path target, String name) throws IOException {
        Path history = versionsDir();
        Files.createDirectories(history);
        String stamp = java.time.LocalDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        Files.copy(target, history.resolve(name + "." + stamp + ".json"),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private boolean knownRole(String roleId) {
        return knownRoles().contains(roleId);
    }

    /** 角色清单来自调用方注入；没注入时至少认内置的三个。 */
    private List<String> knownRoles() {
        if (roleIds != null) {
            try {
                var ids = roleIds.get();
                if (ids != null && !ids.isEmpty()) return ids;
            } catch (Exception ignored) {
                // 读不到角色库就退回内置清单，不能因此让创建失败
            }
        }
        return Role.builtins().stream().map(Role::id).toList();
    }

    private static final int MAX_STEPS = 20;

    // ---- Loading ---------------------------------------------------------------------------------

    List<Spec> all() {
        Path dir = projectRoot.resolve(DIR);
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(path -> path.toString().endsWith(".json"))
                .sorted()
                .map(this::read)
                .filter(Objects::nonNull)
                .filter(spec -> assigned(spec.name()))
                .toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    /**
     * Files that exist but could not be read. Surfacing these matters: silently skipping a spec looks
     * identical to having no specs at all, which is exactly the wrong thing to tell a user.
     */
    List<String> problems() {
        Path dir = projectRoot.resolve(DIR);
        if (!Files.isDirectory(dir)) return List.of();
        var problems = new ArrayList<String>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path path : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".json")).sorted()::iterator) {
                String name = path.getFileName().toString();
                try {
                    var root = JSON.readTree(stripBom(Files.readString(path)));
                    if (root.path("steps").isArray() && !root.path("steps").isEmpty()) continue;
                    problems.add(name + "：没有可执行的 steps");
                } catch (Exception invalid) {
                    problems.add(name + "：" + invalid.getClass().getSimpleName()
                        + (invalid.getMessage() == null ? "" : " " + firstLine(invalid.getMessage())));
                }
            }
        } catch (IOException unreadable) {
            problems.add("读取 workflows/ 失败：" + unreadable.getMessage());
        }
        return List.copyOf(problems);
    }

    /** Windows tools routinely write a UTF-8 BOM; Jackson refuses it, so strip it before parsing. */
    static String stripBom(String text) {
        return text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        String line = newline < 0 ? text : text.substring(0, newline);
        return line.length() > 160 ? line.substring(0, 160) + "…" : line;
    }

    private Spec find(String name) {
        if (!assigned(name))
            throw new IllegalArgumentException("工作流「" + name + "」不在当前智能体的职责范围内。可用："
                + String.join("、", all().stream().map(Spec::name).toList()));
        for (var spec : all()) if (spec.name().equals(name)) return spec;
        throw new IllegalArgumentException("没有这个工作流：" + name + "。可选："
            + String.join("、", all().stream().map(Spec::name).toList()));
    }

    /** Parsed by hand so an unfamiliar field (an old spec's {@code trigger}) is ignored, not fatal. */
    private Spec read(Path file) {
        try {
            var root = JSON.readTree(stripBom(Files.readString(file)));
            String name = root.path("name").asText(file.getFileName().toString().replace(".json", ""));
            String description = root.path("description").asText("");
            String scenario = root.path("scenario").asText("");
            var roles = new ArrayList<String>();
            var rolesNode = root.path("roles");
            if (rolesNode.isArray()) for (var item : rolesNode) roles.add(item.asText());
            var steps = new ArrayList<Step>();
            var stepsNode = root.path("steps");
            if (stepsNode.isArray()) {
                for (var item : stepsNode) {
                    String tool = item.path("tool").asText("");
                    if (tool.isBlank()) continue;
                    steps.add(new Step(tool, item.path("arguments").asText(""),
                        item.path("rationale").asText(""), item.path("scenario").asText("")));
                }
            }
            if (steps.isEmpty()) return null;
            return new Spec(name, description, scenario, roles, steps);
        } catch (Exception invalid) {
            return null;
        }
    }

    private static String abbreviate(String text, int limit) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    /** A step is usable when the tool exists and this role is allowed to call it. */
    private boolean usable(String tool) {
        return registry.find(tool).filter(candidate -> role.allows(candidate.name())).isPresent();
    }

    /**
     * Accept the shorthand a human actually writes. A workflow author puts the value, not a JSON
     * envelope, so {@code "arguments": "README.md"} must mean {@code {"path": "README.md"}} when the
     * tool has exactly one required parameter. Anything genuinely broken gets a message that names the
     * problem instead of a parser stack trace.
     */
    static String normalize(ToolSpec tool, String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) return "{}";
        if (text.startsWith("{")) return text;
        var required = requiredNames(tool);
        // A tool that declares no required parameter cannot be introspected, so pass the text through
        // and let its handler decide — guessing a parameter name would be worse than being literal.
        if (required.isEmpty()) return text;
        if (required.size() == 1) {
            try {
                var mapper = new ObjectMapper();
                return mapper.writeValueAsString(Map.of(required.get(0), text));
            } catch (Exception impossible) {
                throw new IllegalArgumentException("参数无法序列化：" + text);
            }
        }
        throw new IllegalArgumentException("「" + tool.name() + "」需要 JSON 对象参数"
            + "，必需字段：" + String.join("、", required)
            + "；收到的是：" + abbreviate(text, 120));
    }

    private static List<String> requiredNames(ToolSpec tool) {
        var node = tool.parameters().get("required");
        if (!(node instanceof List<?> list)) return List.of();
        var names = new ArrayList<String>();
        for (var item : list) if (item != null) names.add(item.toString());
        return names;
    }
}
