package life.spf;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;

/** Project tasks and a workbench conversation backed by the local memory store. */
final class AssistantService {
    private static final String SESSION = "@workbench";
    private static final Set<String> GROUPS = Set.of("short","long","future");
    private static final Set<String> STATUSES = Set.of("planned","active","done");
    private static final Pattern ADD_TASK = Pattern.compile("^(?:请)?(?:帮我)?(?:添加|新增|创建|记录|新建)(?:一个)?[ \\t]*(短期|长期|未来)任务[ \\t]*[：:][ \\t]*(.+)$");
    // The user asks the agent about itself / this project — answer from the live code self-portrait.
    private static final Pattern SELF_QUESTION = Pattern.compile(
        "你是什么|你是谁|你自己|介绍一下你|你的架构|你怎么工作|你是怎么|你有哪些(模块|功能|能力)|你能做什么|你的能力|你的模块|这个项目|整个项目|项目架构|项目结构|自我认识|认识自己|了解自己");
    private static final List<ModelOption> MODELS = List.of(
        new ModelOption("deepseek-v4-pro","DeepSeek V4 Pro"),
        new ModelOption("deepseek-v4-flash","DeepSeek V4 Flash"));
    private static final List<Skill> BUILTIN = List.of(
        new Skill("任务管理","按时间规划项目任务并更新状态。","builtin"),
        new Skill("项目记忆","从六层记忆查看记录、来源与版本。","builtin"),
        new Skill("源码检索","在当前项目中按文本查找文件和行号。","builtin"),
        new Skill("Office 文档预览","通过本地桌面服务按页、节或工作表预览文档。","builtin"));
    private static final ObjectMapper JSON = new ObjectMapper();
    private final LifeTwinRuntime runtime;
    private final Memory memory;
    private final Path project;
    private final Workbench.ChatModel model;

    private CourseworkAgent courseAgent;
    void courseAgent(CourseworkAgent agent) { this.courseAgent=agent; }
    private final Semaphore chat = new Semaphore(1);
    // The chat's own hands: look things up online, and try code in a sandbox.
    private final WebTools web = new WebTools();
    private final Sandbox sandbox = new Sandbox(Path.of(
        System.getenv().getOrDefault("TMPDIR", System.getProperty("java.io.tmpdir"))).resolve("lifetwin-sandbox"));
    private static final Pattern WEB_ASK = Pattern.compile("你能?联网|能不能联网|能上网|会联网|可以联网|有没有联网|联网吗|能搜索吗");
    private static final Pattern WEB_SEARCH = Pattern.compile("^(?:请)?(?:帮我)?(?:上网)?(?:联网)?(?:搜索|搜一下|搜一搜|查一下|查查|查询|搜|谷歌|百度一下|网上查查?)[：: ]*(.+)$");
    private static final Pattern CODE_RUN = Pattern.compile("(写|跑|运行|执行)(一段|个|段)?(代码|脚本|程序|python)|用代码(算|跑|做)|算一下.*(用代码)?");

    record ModelOption(String id, String label) {}
    record Task(String id, String title, String group, String status) {}
    record Skill(String name, String description, String kind) {}
    /**
     * 界面一次拿全的状态。
     *
     * <p>{@code contextUsed}/{@code contextWindow} 是持续显示的「上下文额度」——比弹一次
     * 「已压缩」的提示有用得多：用户能随时看到还剩多少，而不是等它偷偷压完再被通知一句。
     */
    record State(List<ModelOption> models, List<Task> tasks, List<Skill> skills, List<Memory.Message> messages,
                 String session, List<Memory.Chat> chats, boolean fullAccess, int contextUsed, int contextWindow) {}
    record Reply(String answer, String model) {}

    /** 「完全放开」开关由工作台注入，避免这个服务反过来依赖智能体。 */
    private java.util.function.BooleanSupplier fullAccess = () -> false;
    void fullAccess(java.util.function.BooleanSupplier supplier) {
        this.fullAccess = supplier == null ? () -> false : supplier;
    }

    AssistantService(LifeTwinRuntime runtime, Path project, Workbench.ChatModel model) {
        this.runtime = runtime;
        this.memory = runtime.store();
        this.project = project;
        this.model = model;
    }

    State newChat() throws Exception {
        synchronized(runtime) {
            return state(memory.newChat(memory.projectScope(project.toString())));
        }
    }

    State state() throws Exception { return state(SESSION); }
    State state(String session) throws Exception {
        synchronized (runtime) {
            String scope = memory.projectScope(project.toString());
            var facts = memory.current(scope);
            var skills = new ArrayList<>(BUILTIN);
            for (var fact : facts) {
                if (fact.kind().equals("verified-navigation")) {
                    var rule = JSON.readValue(fact.body(),NavigationSkills.Rule.class);
                    skills.add(new Skill(fact.subject().substring("navigation/".length()),
                        rule.term() + " → " + rule.expectedLocation(),"verified"));
                }
            }
            var chats=memory.chats(scope);
            checkSession(session,chats);
            var models = new ArrayList<>(MODELS);
            model.customModels().forEach((id,label) -> models.add(new ModelOption(id,label)));
            int contextWindow=life.spf.LifeContext.windowFromEnvironment();
            int contextUsed=life.spf.LifeContext.estimateTokens(memory.agentMessages(scope,session,400));
            return new State(models,tasks(facts),skills,memory.chatMessages(scope,session,50),session,chats,
                fullAccess.getAsBoolean(),contextUsed,contextWindow);
        }
    }

    Task create(String title, String group) throws Exception {
        synchronized (runtime) {
            return create(memory.projectScope(project.toString()),title,group);
        }
    }

    private Task create(String scope, String title, String group) throws java.sql.SQLException {
        if (!GROUPS.contains(group) || title.isBlank() || title.length() > 240)
            throw new IllegalArgumentException("请选择有效的任务分类，标题长度为 1 至 240 字。");
        Memory.checkText(title);
        String id = "task/" + group + "/" + UUID.randomUUID();
        // 待办就是记忆里的一类条目（commitment-open），不再单开一套「任务」存储：
        // 这样它会进提示词、能被智能体自己勾掉，界面上的看板只是这张表的一个视图。
        memory.append(scope, id, 0, title, "local user", "commitment-open");
        return new Task(id, title, group, "planned");
    }

    Task update(String id, String status) throws Exception {
        if (id.isBlank() || id.length() > 240 || !STATUSES.contains(status))
            throw new IllegalArgumentException("请选择有效的任务和状态。");
        synchronized (runtime) {
            String scope = memory.projectScope(project.toString());
            var prior = memory.latest(scope,id).orElseThrow(() -> new IllegalArgumentException("任务不存在。"));
            Task task = task(prior);
            if (task == null) throw new IllegalArgumentException("任务不存在。");
            if (task.status().equals(status)) return task;
            boolean legacy = prior.kind().equals("task-checkpoint");
            String stored = status.equals("planned") ? "open" : status;
            // 老条目（task-checkpoint，正文里带 "open: " 前缀）继续按老格式写，避免正文被改写；
            // 新条目统一成 commitment-* + 纯标题。
            memory.append(scope,id,prior.version(), legacy ? stored + ": " + task.title() : prior.body(),
                "local user", legacy ? "task-checkpoint" : "commitment-" + stored);
            return new Task(id,task.title(),task.group(),status);
        }
    }

    private static List<Task> tasks(List<Memory.Fact> facts) {
        return facts.stream().map(AssistantService::task).filter(Objects::nonNull).toList();
    }

    private static Task task(Memory.Fact fact) {
        String body = fact.body();
        String id = fact.subject();
        return switch (fact.kind()) {
            case "task-checkpoint" -> {
                int split = body.indexOf(": ");
                if (split < 0) yield new Task(id,body,"short","active");
                var path = id.split("/",3);
                String group = path.length == 3 && GROUPS.contains(path[1]) ? path[1] : "short";
                String status = switch (body.substring(0,split)) {
                    case "done" -> "done";
                    case "active" -> "active";
                    case "cancelled" -> null;
                    default -> "planned";
                };
                yield status == null ? null : new Task(id,body.substring(split + 2),group,status);
            }
            case "commitment-open","commitment-active","commitment-done","commitment-dropped" -> {
                // 新条目：正文就是标题（老条目可能在第二行另起正文），分类从 subject 里取。
                var path = id.split("/",3);
                String group = path.length == 3 && GROUPS.contains(path[1]) ? path[1] : "short";
                String title = MemoryTools.body(body);
                int newline = title.indexOf('\n');
                String status = switch (fact.kind()) {
                    case "commitment-active" -> "active";
                    case "commitment-done" -> "done";
                    case "commitment-dropped" -> null;
                    default -> "planned";
                };
                yield status == null ? null
                    : new Task(id, newline < 0 ? title : title.substring(0, newline), group, status);
            }
            default -> null;
        };
    }

    boolean acquireChat() { return chat.tryAcquire(); }

    void releaseChat() { chat.release(); }

    private static void checkSession(String session,List<Memory.Chat> chats) {
        if (chats.stream().noneMatch(chat -> chat.id().equals(session)))
            throw new IllegalArgumentException("当前项目中找不到这个对话");
    }

    Reply reply(String modelId, String question) throws Exception { return reply(modelId,question,SESSION); }
    Reply reply(String modelId, String question,String session) throws Exception {
        if (MODELS.stream().noneMatch(option -> option.id().equals(modelId)) && !model.customModels().containsKey(modelId))
            throw new IllegalArgumentException("请选择可用的模型。");
        String scope;
        ConversationService.Prompt prompt;
        var taskCommand = ADD_TASK.matcher(question);
        synchronized (runtime) {
            scope = memory.projectScope(project.toString());
            checkSession(session,memory.chats(scope));
            // Learning flywheel: distill any durable preference/correction from this turn into SEMANTIC.
            try { new LearningLoop(memory).observe(scope, question, "workbench"); }
            catch (Exception learnSkip) { /* never block a reply on learning capture */ }
            var context = new StringBuilder();
            for (var fact : memory.current(scope)) {
                Task task = task(fact);
                if (task == null) continue;
                String details = fact.kind().startsWith("commitment-") ? fact.body() : task.title();
                String line = "%s [%s] %s%n".formatted(task.group(),task.status(),details);
                if (context.length() + line.length() <= 3000) context.append(line);
            }
            prompt = ConversationService.prepare(memory,scope,session,question,context.toString());
            String intent=question.toLowerCase(Locale.ROOT).replaceAll("\\s+","");
            if (SELF_QUESTION.matcher(intent).find()) {
                String portrait;
                try { portrait = new ProjectDigest().build(project); }
                catch (Exception scan) { portrait = "（暂时无法读取自身代码）"; }
                String answer = model.answer(modelId, portrait,
                    question + "\n（只依据上面的「自我认识」回答，如实说明自己的模块、机制和能力，不要编造不存在的功能。）");
                if (answer == null || answer.isBlank()) answer = portrait;
                memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId);
                return new Reply(answer,modelId);
            }
            if (taskCommand.matches()) {
                String group = switch (taskCommand.group(1)) {
                    case "短期" -> "short";
                    case "长期" -> "long";
                    default -> "future";
                };
                String taskTitle = taskCommand.group(2).strip();
                String answer = "已添加" + taskCommand.group(1) + "任务「" + taskTitle + "」。";
                memory.transaction(() -> {
                    create(scope,taskTitle,group);
                    memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId);
                });
                return new Reply(answer,modelId);
            }
        }
        String followup=question.toLowerCase(Locale.ROOT).replaceAll("\\s+","");
            if (courseAgent!=null && question.strip().matches("(请|帮我|请帮我)?(查一下|看看|查看|检查|同步|查询)(我的)?(学习通)?作业[吧。！!？?]?")) {
                var status=courseAgent.start();
                String answer="已启动学习通检查，课程："+status.settings().course()+"。进度和初稿可在任务计划的学习通作业中查看。";
                synchronized(runtime) { memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId); }
                return new Reply(answer,modelId);
            }
        // Web search: run a real query and answer grounded in the results (not "I have no tools").
        var searchCmd = WEB_SEARCH.matcher(question.strip());
        if (searchCmd.matches()) {
            String query = searchCmd.group(1).strip();
            String answer;
            try {
                var hits = web.search(query, 6);
                if (hits.isEmpty()) answer = "联网搜了「" + query + "」，但没拿到结果，可能是这个词太生僻或网络受限。";
                else {
                    var evidence = new StringBuilder("联网搜索「" + query + "」的结果：\n");
                    for (var h : hits) evidence.append("- ").append(h.title()).append(" | ").append(h.url())
                        .append("\n  ").append(h.snippet()).append("\n");
                    answer = model.answer(modelId, evidence.toString(),
                        question + "\n（依据上面的实时联网搜索结果作答，给出要点并标明来源链接；结果不足就说不足，不要编造。）");
                    if (answer == null || answer.isBlank()) answer = evidence.toString();
                }
            } catch (Exception webDown) {
                answer = "联网搜索没成功（" + webDown.getClass().getSimpleName() + "）。本机只有 cn.bing 可达，可能被网络拦了。";
            }
            synchronized (runtime) { memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId); }
            return new Reply(answer,modelId);
        }
        // Capability question "你能联网吗": answer truthfully YES and invite a query.
        if (WEB_ASK.matcher(question).find()) {
            String answer = "能。我可以联网搜索（web-search，走 cn.bing）和抓网页正文（web-fetch，带内网防护）。"
                + "你直接说「搜索 <关键词>」或「查一下 <内容>」，我就去查并按结果回答。"
                + "（抓取内网/本机地址会被安全护栏拒绝。）";
            synchronized (runtime) { memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId); }
            return new Reply(answer,modelId);
        }
        // Run code: let the model write a Python snippet, run it in the sandbox, report real output.
        if (CODE_RUN.matcher(question.replaceAll("\\s+","")).find()) {
            String answer;
            try {
                String code = model.answer(modelId, question,
                    "只输出一段可直接运行的 Python 代码完成这个请求，不要解释、不要 Markdown 代码围栏，结果用 print 输出。");
                code = code.replaceAll("(?s)```[a-zA-Z]*\\n?","").replaceAll("```","").strip();
                var r = sandbox.runPython(code);
                answer = "我在沙箱里跑了这段代码：\n\n" + code + "\n\n--- 运行结果（exit=" + r.exitCode()
                    + (r.timedOut()?" 超时":"") + "）---\n" + (r.output().isBlank()?"(无输出)":r.output());
            } catch (Exception runFail) {
                answer = "沙箱执行没成功：" + runFail.getMessage();
            }
            synchronized (runtime) { memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId); }
            return new Reply(answer,modelId);
        }
        String answer = model.answer(modelId,prompt.context()
            + "\n本地工作台支持通过「添加短期任务：标题」「添加长期任务：标题」「添加未来任务：标题」直接登记任务。"
            + "你具备联网搜索(说“搜索/查一下 X”)和沙箱跑 Python(说“写段代码/算一下”)的能力。"
            + "对于普通对话，请协助分析任务，勿声称已更改任务。"
            + "\n思考方式：遇到需要推理的问题，先把它拆成几个小问题，按「我的思路：1… 2… 3…」逐步想清楚，"
            + "再给出结论；简单问题可直接答，不必硬凑步骤。可以在开头用一个贴合心情的颜文字表达思考状态。",question);
        if (answer == null || answer.isBlank()) throw new IllegalStateException("Model returned no answer");
        synchronized (runtime) {
            memory.saveTurn(scope,session,prompt.fingerprint(),question,answer,modelId);
        }
        return new Reply(answer,modelId);
    }
}

