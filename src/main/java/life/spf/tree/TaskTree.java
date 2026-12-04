package life.spf.tree;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作树定义：任务结构本身，与某一次执行无关。
 *
 * <p>为什么需要它：现在的能力是「一串有序的工具调用」（工作流）。那够表达「先读再写」，
 * 但不够表达三件事——<b>这一步要等谁</b>（依赖）、<b>做出什么才算这一步过了</b>（验收）、
 * <b>这块能不能整体换掉</b>（子树替换）。这三件事缺一个，长任务就只能靠人盯着。
 *
 * <p>定义与运行记录严格分开：这里只有「要交付什么、分几支、谁等谁、怎样算过」。
 * 谁在什么渠道、第几次跑、消费了哪些事件，全在 {@link TaskRun} 里。
 * 混在一起的后果是：改了做法之后，历史运行记录会被悄悄改写。
 */
public record TaskTree(String id, int version, String goal, List<Node> nodes) {

    /** 节点类型。线性任务只需要 {@link #SEQ}；并行的材料整理用 {@link #PARALLEL}；条件分支用 {@link #BRANCH}。 */
    public enum Kind { SEQ, PARALLEL, BRANCH }

    /**
     * 一个节点。
     *
     * @param id         树内唯一
     * @param goal       子目标，写给人看
     * @param deps       前置节点：它们全部 DONE 之后才轮到这里
     * @param capability 需要的工具名（空表示不需要特定工具）；用来在安装/替换子树时校验
     * @param accept     通过标准，写清「凭什么算做完了」
     * @param kind       节点类型
     */
    public record Node(String id, String goal, List<String> deps, List<String> capability,
                       String accept, Kind kind) {
        public Node {
            deps = deps == null ? List.of() : List.copyOf(deps);
            capability = capability == null ? List.of() : List.copyOf(capability);
            kind = kind == null ? Kind.SEQ : kind;
        }
    }

    public TaskTree {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }

    public Node node(String id) {
        for (var node : nodes) if (node.id().equals(id)) return node;
        return null;
    }

    /**
     * 结构校验。返回问题清单，空表示可用。
     *
     * <p>刻意返回**全部**问题而不是第一个：安装一棵树的失败体验，取决于用户能不能一次看明白哪儿不对。
     */
    public List<String> problems() {
        var issues = new ArrayList<String>();
        if (id == null || id.isBlank()) issues.add("树需要 id");
        if (version < 1) issues.add("版本号必须 ≥ 1");
        if (nodes.isEmpty()) issues.add("树里没有任何节点");
        var seen = new LinkedHashMap<String, Node>();
        for (var node : nodes) {
            if (node.id() == null || node.id().isBlank()) { issues.add("有节点缺少 id"); continue; }
            if (seen.put(node.id(), node) != null) issues.add("节点 id 重复：" + node.id());
            if (node.goal() == null || node.goal().isBlank()) issues.add(node.id() + "：缺少子目标");
            if (node.accept() == null || node.accept().isBlank()) issues.add(node.id() + "：缺少通过标准");
        }
        for (var node : nodes) {
            for (var dep : node.deps()) {
                if (!seen.containsKey(dep)) issues.add(node.id() + "：依赖了不存在的节点 " + dep);
                if (dep.equals(node.id())) issues.add(node.id() + "：不能依赖自己");
            }
        }
        var cycle = cycle();
        if (cycle != null) issues.add("存在循环依赖：" + cycle);
        return issues;
    }

    /** 找出一个环，返回可读路径；没有环返回 null。 */
    public String cycle() {
        var state = new LinkedHashMap<String, Integer>();   // 0 未访问 1 在栈上 2 完成
        for (var node : nodes) state.put(node.id(), 0);
        for (var node : nodes) {
            var path = new ArrayList<String>();
            var found = visit(node.id(), state, path);
            if (found != null) return found;
        }
        return null;
    }

    private String visit(String id, Map<String, Integer> state, List<String> path) {
        var node = node(id);
        if (node == null) return null;
        int mark = state.getOrDefault(id, 0);
        if (mark == 1) {
            var from = path.indexOf(id);
            var loop = new ArrayList<>(path.subList(from < 0 ? 0 : from, path.size()));
            loop.add(id);
            return String.join(" → ", loop);
        }
        if (mark == 2) return null;
        state.put(id, 1);
        path.add(id);
        for (var dep : node.deps()) {
            var found = visit(dep, state, path);
            if (found != null) return found;
        }
        path.remove(path.size() - 1);
        state.put(id, 2);
        return null;
    }

    /**
     * 把现有线性工作流映射成一棵树：一步一个节点，依次依赖前一步。
     *
     * <p>迁移的第一步就是这个——旧格式照常能跑，同时有了可被依赖、可被验收的结构。
     * 只有真正需要并行或条件分支的任务，才在之后手工引入 {@link Kind#PARALLEL} / {@link Kind#BRANCH}。
     */
    public static TaskTree fromSteps(String id, String goal, List<String> tools, List<String> rationales) {
        var nodes = new ArrayList<Node>(tools.size());
        for (int i = 0; i < tools.size(); i++) {
            String nodeId = "n" + (i + 1);
            String why = rationales != null && i < rationales.size() && rationales.get(i) != null
                ? rationales.get(i) : "";
            nodes.add(new Node(nodeId, why.isBlank() ? tools.get(i) : why,
                i == 0 ? List.of() : List.of("n" + i),
                List.of(tools.get(i)),
                "这一步的工具执行成功，且结果满足：" + (why.isBlank() ? tools.get(i) : why),
                Kind.SEQ));
        }
        return new TaskTree(id, 1, goal == null || goal.isBlank() ? id : goal, nodes);
    }

    /** 保存为 JSON（`trees/<id>.v<version>.json`），定义与运行记录分目录存。 */
    public void save(Path dir) throws Exception {
        var json = new tools.jackson.databind.ObjectMapper();
        java.nio.file.Files.createDirectories(dir);
        var root = json.createObjectNode();
        root.put("id", id).put("version", version).put("goal", goal);
        var array = root.putArray("nodes");
        for (var node : nodes) {
            var item = array.addObject();
            item.put("id", node.id()).put("goal", node.goal()).put("accept", node.accept())
                .put("kind", node.kind().name());
            var deps = item.putArray("deps");
            node.deps().forEach(deps::add);
            var capability = item.putArray("capability");
            node.capability().forEach(capability::add);
        }
        java.nio.file.Files.writeString(file(dir), json.writerWithDefaultPrettyPrinter().writeValueAsString(root),
            java.nio.charset.StandardCharsets.UTF_8);
    }

    public Path file(Path dir) { return dir.resolve(TaskRun.requireSafeId(id, "树编号") + ".v" + version + ".json"); }

    /**
     * 读回一棵树。
     *
     * <p>结构问题不在这里抛，而是交给 {@link #problems()}：恢复运行时要能「先打开、再把哪儿不对说清楚」，
     * 直接抛异常会让一条历史记录变成打不开的文件。
     */
    public static TaskTree load(Path file) throws Exception {
        var json = new tools.jackson.databind.ObjectMapper();
        var root = json.readTree(java.nio.file.Files.readString(file,
            java.nio.charset.StandardCharsets.UTF_8));
        var nodes = new ArrayList<Node>();
        var nodesNode = root.path("nodes");
        if (nodesNode.isArray()) {
            for (var item : nodesNode) {
                var deps = new ArrayList<String>();
                var depsNode = item.path("deps");
                if (depsNode.isArray()) for (var dep : depsNode) deps.add(dep.asText(""));
                var capability = new ArrayList<String>();
                var capabilityNode = item.path("capability");
                if (capabilityNode.isArray()) for (var name : capabilityNode) capability.add(name.asText(""));
                Kind kind;
                try {
                    kind = Kind.valueOf(item.path("kind").asText(Kind.SEQ.name()));
                } catch (IllegalArgumentException unknown) {
                    kind = Kind.SEQ;
                }
                nodes.add(new Node(item.path("id").asText(""), item.path("goal").asText(""),
                    deps, capability, item.path("accept").asText(""), kind));
            }
        }
        return new TaskTree(root.path("id").asText(""), root.path("version").asInt(1),
            root.path("goal").asText(""), nodes);
    }
}
