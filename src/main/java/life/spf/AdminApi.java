package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 面向界面的管理接口：角色、智能体、工作流、定时任务、已学偏好。
 *
 * <p>存在的理由是可用性。这些东西以前只能在对话里让智能体自己去改——对不熟悉这套概念的人来说
 * 等于没有入口。把它们暴露成普通的增删改查，界面上才能做成"填个表、点保存"。
 *
 * <p>所有写入都走和对话里同一条持久化路径（版本化修订），所以从界面改和从对话改留下同样的审计痕迹，
 * 不会出现两套真相。
 */
final class AdminApi {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Memory memory;
    private final String scope;
    private final Path projectRoot;
    private final RoleStore roles;
    private final AgentStore agents;
    private final Scheduler scheduler;
    private final ToolRegistry allTools;
    private final ToolMastery mastery;
    /** 工作树运行记录的入口；没有配置数据目录时为 null（老构造点）。 */
    private final life.spf.tree.RunStore runs;
    /** 工作树驱动器；没有模型的入口（老构造点、没有原生模型的进程）为 null。 */
    private final life.spf.tree.TreeDriver driver;

    AdminApi(Memory memory, String scope, Path projectRoot, Scheduler scheduler, ToolRegistry allTools) {
        this(memory, scope, projectRoot, scheduler, allTools, null, null, null);
    }

    AdminApi(Memory memory, String scope, Path projectRoot, Scheduler scheduler, ToolRegistry allTools,
             ToolMastery mastery) {
        this(memory, scope, projectRoot, scheduler, allTools, mastery, null, null);
    }

    AdminApi(Memory memory, String scope, Path projectRoot, Scheduler scheduler, ToolRegistry allTools,
             ToolMastery mastery, life.spf.tree.RunStore runs) {
        this(memory, scope, projectRoot, scheduler, allTools, mastery, runs, null);
    }

    AdminApi(Memory memory, String scope, Path projectRoot, Scheduler scheduler, ToolRegistry allTools,
             ToolMastery mastery, life.spf.tree.RunStore runs, life.spf.tree.TreeDriver driver) {
        this.memory = memory;
        this.scope = scope;
        this.projectRoot = projectRoot;
        this.roles = new RoleStore(memory);
        this.agents = new AgentStore(memory);
        this.scheduler = scheduler;
        this.allTools = allTools;
        this.mastery = mastery;
        this.runs = runs;
        this.driver = driver;
    }

    boolean available() { return true; }

    /** GET 请求：只读清单。 */
    Object read(String resource) throws Exception {
        // 单条运行记录用 runs/<任务编号>，列表用 runs；分开是为了列表页不必下载每条流水。
        if (resource.equals("runs")) return runList();
        if (resource.startsWith("runs/")) return runDetail(resource.substring("runs/".length()));
        return switch (resource) {
            case "agents" -> agentList();
            case "roles" -> roleList();
            case "tools" -> toolList();
            case "schedules" -> scheduleList();
            case "learned" -> learnedList();
            case "workflows" -> workflowList();
            case "workflow-versions" -> workflowVersions();
            case "mastery" -> masteryList();
            case "overview" -> overview();
            default -> throw new IllegalArgumentException("没有这个管理资源：" + resource);
        };
    }

    /** POST 请求：改一件事，返回改完之后的清单，界面直接替换即可。 */
    Object write(String resource, JsonNode body) throws Exception {
        switch (resource) {
            case "agents" -> writeAgent(body);
            case "roles" -> writeRole(body);
            case "schedules" -> writeSchedule(body);
            case "learned" -> writeLearned(body);
            case "workflows" -> writeWorkflow(body);
            case "workflow-versions" -> writeWorkflowVersion(body);
            case "mastery" -> writeMastery(body);
            case "runs" -> writeRun(body);
            default -> throw new IllegalArgumentException("没有这个管理资源：" + resource);
        }
        return read(resource.startsWith("runs") ? "runs" : resource);
    }

    // ---- Workflow versions -----------------------------------------------------------------------

    /** 加装区里自动备份的样子：extensions/.versions/workflows/<名字>.<时间戳>.json */
    private Path versionsDirectory() { return projectRoot.resolve("extensions/.versions/workflows"); }

    /**
     * 工作流的历史备份。每次覆盖前都会留一份，这是「加装也能反悔」的可见部分。
     */
    private List<Object> workflowVersions() {
        var out = new ArrayList<Object>();
        Path dir = versionsDirectory();
        if (!Files.isDirectory(dir)) return out;
        try (var files = Files.list(dir)) {
            files.filter(path -> path.toString().endsWith(".json"))
                .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                .forEach(path -> {
                    String file = path.getFileName().toString();
                    String stem = file.substring(0, file.length() - ".json".length());
                    int dot = stem.indexOf('.');
                    String name = dot < 0 ? stem : stem.substring(0, dot);
                    String stamp = dot < 0 ? "" : stem.substring(dot + 1);
                    long size;
                    try {
                        size = Files.size(path);
                    } catch (java.io.IOException unreadable) {
                        size = 0;
                    }
                    out.add(JSON.createObjectNode()
                        .put("workflow", name)
                        .put("stamp", stamp)
                        .put("size", size));
                });
        } catch (java.io.IOException unreadable) {
            return List.of();
        }
        return out;
    }

    /** 回退到某个备份。回退前先把当前版本也备份一份，所以回退本身还能再撤回。 */
    private void writeWorkflowVersion(JsonNode body) throws Exception {
        String action = required(body, "action");
        if (!"rollback".equals(action))
            throw new IllegalArgumentException("工作流版本只支持 rollback（回退），不支持 " + action);
        String name = required(body, "name");
        String stamp = text(body, "stamp", "");

        Path dir = versionsDirectory();
        Path chosen = null;
        if (Files.isDirectory(dir)) {
            try (var files = Files.list(dir)) {
                chosen = files.filter(path -> path.getFileName().toString().startsWith(name + "."))
                    .filter(path -> path.toString().endsWith(".json"))
                    .filter(path -> stamp.isBlank()
                        || path.getFileName().toString().contains("." + stamp + "."))
                    .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .findFirst().orElse(null);
            }
        }
        if (chosen == null)
            throw new IllegalArgumentException(stamp.isBlank()
                ? "工作流「" + name + "」没有可回退的备份"
                : "找不到时间戳为 " + stamp + " 的备份");

        Path target = projectRoot.resolve("workflows").resolve(name + ".json");
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            String now = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            Files.createDirectories(dir);
            Files.copy(target, dir.resolve(name + "." + now + ".json"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(target, Files.readString(chosen),
            java.nio.charset.StandardCharsets.UTF_8);
    }

    // ---- Mastery ---------------------------------------------------------------------------------

    /**
     * 「已掌握的用法」：哪些调用因为被批准够次数而不再追问。
     *
     * <p>这一页存在的意义就是可控。私人化的前提是能看见、能收回；
     * 看不见的自动放行等于把权限悄悄交出去。
     */
    private List<Object> masteryList() {
        var out = new ArrayList<Object>();
        if (mastery == null) return out;
        for (var entry : mastery.entries()) {
            String scenario = entry.scenario();
            int cut = scenario.indexOf(life.spf.agent.Gate.SCENARIO_SEPARATOR);
            String arguments = cut < 0 ? "" : scenario.substring(cut + 1);
            out.add(JSON.createObjectNode()
                .put("scenario", scenario)
                .put("tool", entry.tool())
                .put("arguments", arguments.length() > 300 ? arguments.substring(0, 300) + "…" : arguments)
                .put("approvals", entry.approvals())
                .put("corrections", entry.corrections())
                .put("mastered", entry.mastered())
                .put("threshold", mastery.threshold()));
        }
        return out;
    }

    private void writeMastery(JsonNode body) {
        if (mastery == null) throw new IllegalStateException("当前运行没有启用掌握度");
        String action = required(body, "action");
        if (!"revoke".equals(action))
            throw new IllegalArgumentException("掌握度只支持 revoke（撤销），不支持 " + action);
        String scenario = required(body, "scenario");
        if (!mastery.revoke(scenario))
            throw new IllegalStateException("没有这条记录，可能已经被撤销");
    }

    // ---- Task tree runs（工作树） -----------------------------------------------------------------

    /**
     * 工作树的运行记录。
     *
     * <p>这一页的意义只有一个：<b>关掉窗口之后还能看见「做到哪了、为什么停」</b>。
     * 以前这件事只存在于对话上下文里，进程一退出就等于失忆——对一个要跨天做的任务，
     * 那等于没有这个功能。所以这里读的是落盘的运行记录，打开（open）时顺手做崩溃恢复。
     */
    private life.spf.tree.RunStore runsOrFail() {
        if (runs == null) throw new IllegalStateException("当前工作台没有配置运行记录目录，看不到工作树");
        return runs;
    }

    private List<Object> runList() {
        var out = new ArrayList<Object>();
        if (runs == null) return out;
        for (var run : runs.all()) {
            try {
                out.add(runNode(run, runs.treeOf(run), false));
            } catch (Exception missingTree) {
                // 树定义丢了也要看得见这条运行：静默消失比报错更难查。
                out.add(JSON.createObjectNode()
                    .put("taskId", run.taskId()).put("goal", run.goal())
                    .put("treeId", run.treeId()).put("treeVersion", run.treeVersion())
                    .put("error", missingTree.getMessage() == null ? "工作树定义缺失" : missingTree.getMessage()));
            }
        }
        return out;
    }

    private Object runDetail(String taskId) throws Exception {
        var store = runsOrFail();
        // open() 而不是 load()：界面看到的应该是「已经收回来、可以接着做」的状态。
        var run = store.open(taskId);
        return runNode(run, store.treeOf(run), true);
    }

    private ObjectNode runNode(life.spf.tree.TaskRun run, life.spf.tree.TaskTree tree, boolean detail) {
        var ready = run.ready(tree);
        var node = JSON.createObjectNode()
            .put("taskId", run.taskId())
            .put("goal", run.goal())
            .put("treeId", run.treeId())
            .put("treeVersion", run.treeVersion())
            .put("channel", run.channel())
            .put("startedAt", run.startedAt().toString())
            .put("finished", run.finished())
            .put("progress", life.spf.tree.TreeRunner.progress(tree, run))
            .put("verdict", life.spf.tree.TreeRunner.verdict(tree, run))
            .put("receipt", run.receipt());
        var nodes = JSON.createArrayNode();
        for (var item : tree.nodes()) {
            var status = run.states().getOrDefault(item.id(), life.spf.tree.TaskRun.Status.WAITING_MATERIAL);
            nodes.add(JSON.createObjectNode()
                .put("id", item.id())
                .put("goal", item.goal())
                .put("accept", item.accept())
                .put("status", status.name())
                .put("label", life.spf.tree.TaskRun.label(status))
                .put("attempts", run.attemptOf(item.id()))
                .put("result", run.result(item.id()))
                .put("ready", ready.contains(item.id())));
        }
        node.set("nodes", nodes);
        // 驱动器那一段：谁在推、推到什么时候、上一次为什么停。界面据此决定「取消」要不要亮，
        // 也据此在「为什么停在这里」之外多说一句「是谁让它停的」。
        var recorded = run.drive();
        node.put("driveHolder", recorded.holder());
        node.put("driveStop", recorded.stop());
        node.put("driving", runs != null && life.spf.tree.TreeDriver.driving(runs, run.taskId()));
        if (recorded.until() != null) node.put("driveUntil", recorded.until().toString());
        if (detail) {
            var log = JSON.createArrayNode();
            run.log().forEach(line -> log.add(line));
            node.set("log", log);
            node.put("record", runs == null ? "" : runs.report(run, tree));
        }
        return node;
    }

    private void writeRun(JsonNode body) throws Exception {
        var store = runsOrFail();
        String action = text(body, "action", "open");
        if (action.equals("start")) {
            String goal = required(body, "goal");
            String workflow = text(body, "workflow", "").strip();
            var steps = new ArrayList<String>();
            var stepsNode = body.path("steps");
            if (stepsNode.isArray()) {
                for (var item : stepsNode) {
                    String step = item.asText("").strip();
                    if (!step.isEmpty()) steps.add(step);
                }
            }
            if (workflow.isBlank() && steps.isEmpty())
                throw new IllegalArgumentException("新建工作树要么给 workflow（已有工作流），要么给 steps（一串子目标）");
            var tree = workflow.isBlank()
                ? TreeTools.fromGoals(goal, steps)
                : TreeTools.fromWorkflow(projectRoot, workflow, goal);
            // 界面上没必要让人先想一个编号：留空就按「树名-时间戳」生成，仍然可读、可当文件名。
            String taskId = text(body, "taskId", "").strip();
            if (taskId.isEmpty())
                taskId = tree.id() + "-" + java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            store.start(taskId, tree, "workbench");
            return;
        }
        String taskId = required(body, "taskId");
        // 「让它自己往前推」和「取消」都在这里，和命令行、智能体工具同一个驱动器：
        // 一条运行同时只允许一个驱动器，第二个会被明确拒绝（不是两边各推一步）。
        if (action.equals("drive")) {
            if (driver == null)
                throw new IllegalStateException("当前工作台没有驱动器（没有可用的原生模型），推不动任何一步。"
                    + "手动推进用下面的「标记完成 / 放行 / 重试」");
            int maxSteps = body.path("maxSteps").asInt(life.spf.tree.TreeDriver.DEFAULT_MAX_STEPS);
            int maxMinutes = body.path("maxMinutes").asInt(
                (int) life.spf.tree.TreeDriver.DEFAULT_MAX_WALL_CLOCK.toMinutes());
            driver.drive(taskId, new life.spf.tree.TreeDriver.Limits(Math.max(1, maxSteps),
                java.time.Duration.ofMinutes(Math.max(1, maxMinutes))), null);
            return;
        }
        if (action.equals("cancel")) {
            TreeTools.cancelText(store, taskId);
            return;
        }
        var run = store.open(taskId);
        var tree = store.treeOf(run);
        if (action.equals("open")) {
            store.saveWithRecord(run, tree);
            return;
        }
        String nodeId = required(body, "node");
        if (tree.node(nodeId) == null)
            throw new IllegalArgumentException("这棵树里没有节点 " + nodeId);
        String detail = text(body, "detail", "");
        var updated = switch (action) {
            case "done" -> run.advance(tree, nodeId, life.spf.tree.TaskRun.Status.DONE).withDetail(nodeId, detail);
            case "fail" -> run.advance(tree, nodeId, life.spf.tree.TaskRun.Status.FAILED).withDetail(nodeId, detail);
            case "wait" -> run.advance(tree, nodeId, life.spf.tree.TaskRun.Status.WAITING_APPROVAL)
                .withDetail(nodeId, detail);
            case "retry" -> run.retry(tree, nodeId);
            case "approve" -> run.approve(tree, nodeId);
            default -> throw new IllegalArgumentException(
                "action 只能是 start、open、done、fail、wait、retry、approve、drive、cancel，收到：" + action);
        };
        store.saveWithRecord(updated, tree);
    }

    // ---- Agents ----------------------------------------------------------------------------------

    private List<Object> agentList() throws Exception {
        var out = new ArrayList<Object>();
        var builtins = AgentProfile.builtins().stream().map(AgentProfile::id).toList();
        for (var profile : agents.all()) {
            out.add(JSON.createObjectNode()
                .put("id", profile.id())
                .put("name", profile.name())
                .put("purpose", profile.purpose())
                .put("role", profile.roleId())
                .put("workflows", profile.allWorkflows() ? "*" : String.join(",", profile.workflows()))
                .put("readOnly", profile.readOnly())
                .put("draft", profile.draft())
                .put("builtin", builtins.contains(profile.id())));
        }
        return out;
    }

    private void writeAgent(JsonNode body) throws Exception {
        String action = text(body, "action", "save");
        String id = required(body, "id");
        if (action.equals("reset") || action.equals("discard")) {
            var existing = agents.get(id);
            if (existing.isPresent() && !existing.get().draft() && action.equals("discard"))
                throw new IllegalArgumentException("「" + id + "」已经发布了，不能丢弃；确实要移除请用删除");
            agents.reset(id);
            return;
        }
        if (action.equals("publish")) {
            var existing = agents.get(id).orElseThrow(() ->
                new IllegalArgumentException("没有这个智能体：" + id));
            agents.upsert(existing.published());
            return;
        }
        var workflows = new ArrayList<String>();
        for (String name : text(body, "workflows", "").split("[,\\s]+"))
            if (!name.isBlank()) workflows.add(name.strip());
        // 界面上的保存对"新 id"是草稿、对"已发布的 id"保持发布状态：
        // 编辑一个在用的智能体不该把它悄悄停用。
        boolean draft = agents.get(id).map(AgentProfile::draft).orElse(true);
        agents.upsert(new AgentProfile(id, text(body, "name", id), text(body, "purpose", ""),
            text(body, "role", "assistant"), workflows, body.path("readOnly").asBoolean(false), draft));
    }

    // ---- Roles -----------------------------------------------------------------------------------

    /** 工具清单：名字、风险级别、说明。能力树用它把「这个角色到底能用什么」摊开。 */
    private List<Object> toolList() {
        var out = new ArrayList<Object>();
        for (ToolSpec spec : allTools.all()) {
            out.add(JSON.createObjectNode()
                .put("name", spec.name())
                .put("risk", spec.risk().name())
                .put("description", spec.description()));
        }
        return out;
    }

    private List<Object> roleList() throws Exception {
        var out = new ArrayList<Object>();
        var builtins = Role.builtins().stream().map(Role::id).toList();
        for (var role : roles.all()) {
            var tools = JSON.createArrayNode();
            if (role.tools().isEmpty()) tools.add("*"); else role.tools().forEach(tools::add);
            out.add(JSON.createObjectNode()
                .put("id", role.id())
                .put("name", role.name())
                .put("persona", role.persona())
                .set("tools", tools)
                .put("canDelegate", role.canDelegate())
                .put("maxSteps", role.maxSteps())
                .put("builtin", builtins.contains(role.id())));
        }
        return out;
    }

    private void writeRole(JsonNode body) throws Exception {
        String action = text(body, "action", "save");
        String id = required(body, "id");
        if (action.equals("reset")) {
            roles.reset(id);
            return;
        }
        var tools = new ArrayList<String>();
        var node = body.path("tools");
        if (node.isArray()) for (var item : node) {
            String name = item.asText("").strip();
            if (name.isEmpty() || name.equals("*")) continue;   // "*" 或空 = 不限制
            tools.add(name);
        }
        // 乐观锁必须用当前版本，不能写死 0：写死之后同一个角色的第二次保存
        // 必然报 "Stale version"（Memory.append），再被界面映射成 503「本地服务处理失败」，
        // 等于角色编辑器写一次就废。其它调用点也都是先读版本再追加。
        var role = new Role(id, text(body, "name", id), text(body, "persona", ""), tools,
            body.path("canDelegate").asBoolean(true), body.path("maxSteps").asInt(40));
        roles.save(role, roles.versionOf(role.id()));
    }

    // ---- Schedules -------------------------------------------------------------------------------

    private List<Object> scheduleList() throws Exception {
        if (scheduler == null) return List.of();
        var out = new ArrayList<Object>();
        for (var job : scheduler.all()) {
            var allowed = JSON.createArrayNode();
            job.allowedTools().forEach(allowed::add);
            out.add(JSON.createObjectNode()
                .put("id", job.id())
                .put("name", job.name())
                .put("prompt", job.prompt())
                .put("role", job.roleId())
                .put("everyMinutes", job.everyMinutes())
                .put("dailyAt", job.dailyAt() == null ? "" : job.dailyAt())
                .set("allowedTools", allowed)
                .put("enabled", job.enabled())
                .put("lastRun", job.lastRun() == null ? "" : job.lastRun().toString())
                .put("nextRun", job.nextRun() == null ? "" : job.nextRun().toString())
                .put("lastResult", job.lastResult() == null ? "" : job.lastResult()));
        }
        return out;
    }

    private void writeSchedule(JsonNode body) throws Exception {
        if (scheduler == null) throw new IllegalStateException("当前角色不能管理定时任务");
        String action = text(body, "action", "add");
        String id = text(body, "id", "");
        switch (action) {
            case "add" -> {
                var allowed = new ArrayList<String>();
                var node = body.path("allowedTools");
                if (node.isArray()) for (var item : node) {
                    String name = item.asText("").strip();
                    if (!name.isEmpty()) allowed.add(name);
                }
                scheduler.add(text(body, "name", ""), text(body, "prompt", ""),
                    text(body, "role", "assistant"), text(body, "model", ""),
                    body.path("everyMinutes").asInt(0), text(body, "dailyAt", ""), allowed);
            }
            case "pause" -> scheduler.pause(required(body, "id"), false);
            case "resume" -> scheduler.pause(required(body, "id"), true);
            case "remove" -> scheduler.remove(required(body, "id"));
            case "run" -> scheduler.runNow(required(body, "id"));
            default -> throw new IllegalArgumentException("action 只能是 add/pause/resume/remove/run");
        }
    }

    // ---- Learned preferences ---------------------------------------------------------------------

    private List<Object> learnedList() throws Exception {
        var out = new ArrayList<Object>();
        for (var fact : memory.current(scope)) {
            if (!LearningLoop.KIND.equals(fact.kind())) continue;
            try {
                var node = JSON.readTree(fact.body());
                out.add(JSON.createObjectNode()
                    .put("subject", fact.subject())
                    .put("text", node.path("text").asText(""))
                    .put("count", node.path("count").asInt(1))
                    .put("version", fact.version())
                    .put("origin", fact.origin()));
            } catch (Exception malformed) {
                // A damaged row should not hide the healthy ones.
            }
        }
        return out;
    }

    private void writeLearned(JsonNode body) throws Exception {
        String action = text(body, "action", "");
        if (!action.equals("forget")) throw new IllegalArgumentException("action 只能是 forget");
        memory.forget(scope, required(body, "subject"));
    }

    // ---- Workflows -------------------------------------------------------------------------------

    private List<Object> workflowList() throws Exception {
        var out = new ArrayList<Object>();
        for (var spec : readWorkflows()) out.add(spec);
        return out;
    }

    private List<ObjectNode> readWorkflows() throws Exception {
        var out = new ArrayList<ObjectNode>();
        Path dir = projectRoot.resolve("workflows");
        if (!Files.isDirectory(dir)) return out;
        try (var files = Files.list(dir)) {
            for (Path path : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".json")).sorted()::iterator) {
                try {
                    var root = JSON.readTree(WorkflowTools.stripBom(Files.readString(path)));
                    var steps = JSON.createArrayNode();
                    for (var step : root.path("steps")) {
                        steps.add(JSON.createObjectNode()
                            .put("tool", step.path("tool").asText(""))
                            .put("arguments", step.path("arguments").asText(""))
                            .put("rationale", step.path("rationale").asText("")));
                    }
                    out.add(JSON.createObjectNode()
                        .put("file", path.getFileName().toString())
                        .put("name", root.path("name").asText(path.getFileName().toString().replace(".json", "")))
                        .put("description", root.path("description").asText(""))
                        .put("roles", root.path("roles").isArray()
                            ? String.join(",", textList(root.path("roles"))) : "")
                        .set("steps", steps));
                } catch (Exception broken) {
                    out.add(JSON.createObjectNode()
                        .put("file", path.getFileName().toString())
                        .put("name", path.getFileName().toString())
                        .put("error", "无法解析：" + broken.getClass().getSimpleName()));
                }
            }
        }
        return out;
    }

    private void writeWorkflow(JsonNode body) throws Exception {
        String action = text(body, "action", "save");
        String name = required(body, "name");
        Path dir = projectRoot.resolve("workflows");
        Files.createDirectories(dir);
        Path target = dir.resolve(safeFileName(name));

        if (action.equals("delete")) {
            Files.deleteIfExists(target);
            pruneEmpty(dir);
            return;
        }
        if (!action.equals("save"))
            throw new IllegalArgumentException("action 只能是 save 或 delete");

        var steps = body.path("steps");
        if (!steps.isArray() || steps.isEmpty()) throw new IllegalArgumentException("工作流至少需要一个步骤");
        if (steps.size() > 30) throw new IllegalArgumentException("一个工作流最多 30 个步骤");

        var spec = JSON.createObjectNode();
        spec.put("name", name);
        spec.put("description", text(body, "description", ""));
        var roles = text(body, "roles", "").strip();
        if (!roles.isEmpty()) {
            var list = JSON.createArrayNode();
            for (String role : roles.split("[,\\s]+")) if (!role.isBlank()) list.add(role.strip());
            spec.set("roles", list);
        }
        var out = JSON.createArrayNode();
        int index = 0;
        for (var step : steps) {
            index++;
            String tool = step.path("tool").asText("").strip();
            if (tool.isEmpty()) throw new IllegalArgumentException("第 " + index + " 步缺少工具名");
            // Catch the typo while the user is still looking at the form, not at 23:00 when it runs.
            if (allTools != null && allTools.find(tool).isEmpty())
                throw new IllegalArgumentException("第 " + index + " 步的工具「" + tool + "」不存在。可用工具："
                    + String.join("、", allTools.names()));
            out.add(JSON.createObjectNode()
                .put("tool", tool)
                .put("arguments", step.path("arguments").asText(""))
                .put("rationale", step.path("rationale").asText("")));
        }
        spec.set("steps", out);
        Files.writeString(target, JSON.writeValueAsString(spec), StandardCharsets.UTF_8);
    }

    private void pruneEmpty(Path dir) throws Exception {
        try (var files = Files.list(dir)) {
            if (files.findAny().isEmpty()) Files.deleteIfExists(dir);
        }
    }

    private static String safeFileName(String name) {
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\s]+", "-").strip();
        // 全是非法字符时 cleaned 会变成一串横线，退化成一个稳定可读的名字，而不是造出 "-----.json"。
        if (cleaned.isBlank() || cleaned.matches("-+")) {
            cleaned = "workflow-" + Integer.toHexString(name.hashCode());
        }
        return (cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned) + ".json";
    }

    private static List<String> textList(JsonNode array) {
        var out = new ArrayList<String>();
        for (var item : array) out.add(item.asText(""));
        return out;
    }

    // ---- Overview --------------------------------------------------------------------------------

    /** One call the UI can use for badges: how much of everything exists right now. */
    private ObjectNode overview() throws Exception {
        var node = JSON.createObjectNode();
        node.put("agents", agents.all().size());
        node.put("roles", roles.all().size());
        node.put("workflows", readWorkflows().size());
        node.put("schedules", scheduler == null ? 0 : scheduler.all().size());
        node.put("learned", learnedList().size());
        int due = 0;
        if (scheduler != null) {
            var now = java.time.Instant.now();
            for (var job : scheduler.all())
                if (job.enabled() && job.recurring() && job.nextRun() != null && !job.nextRun().isAfter(now)) due++;
        }
        node.put("schedulesDue", due);
        node.put("runs", runs == null ? 0 : runs.all().size());
        return node;
    }

    private static String text(JsonNode body, String field, String fallback) {
        var node = body == null ? null : body.get(field);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }

    private static String required(JsonNode body, String field) {
        String value = text(body, field, "").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("缺少 " + field);
        return value;
    }
}
