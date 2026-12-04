package life.spf;

import life.spf.model.DeepSeek;
import life.spf.model.ModelProfiles;
import java.nio.file.*;
import java.util.Set;
import java.util.List;

public final class LifeTwin {
    /** 面向使用者的用法说明。只列常用入口，历史命令留在文档里。 */
    static String usage() {
        return """
            用法：lifetwin.ps1 <命令> [参数]

              workbench <项目目录>        打开本地工作台（日常用得最多的就是这条）
              agent-chat <工作区>         在终端里跟智能体连续对话
              agent <工作区> <问题>       问一次就退出；加 --role <角色> 换身份
              qq listen <项目目录>        接收 QQ 消息（来自 QQ 插件，需要 NapCat 在运行）
              tree list                  看跨天做的长任务（工作树运行记录）；tree help 看子命令

            没带参数时只会显示这段说明。工作台里能做的事比命令行多，建议从 workbench 开始。
            """;
    }

    public static void main(String[] args) {
        try {
            dispatch(args);
        } catch (IllegalArgumentException usageError) {
            // 用法错误不该甩出堆栈：说清哪里不对，再给一张用法表。
            System.err.println("错误：" + usageError.getMessage());
            System.err.println();
            System.err.println(usage());
            System.exit(2);
        } catch (Exception failure) {
            // 真正的异常保留堆栈，否则排查不了。
            System.err.println("运行时出错：" + failure);
            failure.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 内置命令名。新增内置命令时记得加进来，否则插件会先拿到它。
     *
     * <p>{@code qq} 特意**不在**这里：内核侧的 QQ 分支已经删了，整条 {@code qq ...} 命令归
     * {@code plugins/lifecore-qq}。名单里留着它会让插件永远收不到命令，而 {@code qq listen .}
     * 会掉进「把 args[1] 当项目目录」的分支去。
     */
    private static final java.util.Set<String> BUILTIN = java.util.Set.of(
        "help", "--help", "-h", "reflect-cloud", "desktop", "workbench", "agent", "agent-chat",
        "identity", "capabilities", "meeting-pack", "calendar-draft", "team-cloud", "review-docx", "queue",
        "persona", "profile", "move", "compare", "skill-publish", "memories", "promise", "fulfil", "due",
        "skill-run", "skill-rollback", "forget", "chat-cloud", "ask-cloud", "task", "experience", "symbol",
        "locate", "verify", "capture", "recall", "correct", "history", "tree");

    /**
     * 这条命令要不要先问插件。
     *
     * <p>插件命令必须排在内置命令之前判断：内置分支里有「把 args[1] 当项目目录」这类假设，
     * 一个插件命令（如 {@code qq listen .}）落进去会被误判成路径错误。
     */
    static boolean askPluginsFirst(String command) {
        return !BUILTIN.contains(command);
    }

    private static void dispatch(String[] args) throws Exception {
        if (args.length == 0) { System.out.print(usage()); return; }
        Path dir = Path.of(System.getenv().getOrDefault("LIFETWIN_DATA", ".lifetwin")).toAbsolutePath();
        if (askPluginsFirst(args[0])) {
            try (var pluginRuntime = new LifeTwinRuntime(dir)) {
                if (extensionCommand(args, dir, pluginRuntime.store())) return;
            } catch (Exception ignored) {
                // 插件这一路失败不该挡住「没有这个命令」的报错。
            }
        }
        if (args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
            System.out.print(usage());
            return;
        }
        if (args[0].equals("reflect-cloud")) {
            if (args.length != 2) throw new IllegalArgumentException("reflect-cloud 需要 1 个参数：<已完成的计划 id>");
            try (var loop = new ActionLoop(dir, java.util.Map.of(), tool -> ActionLoop.Risk.FORBIDDEN)
                    .withReflector(DeepSeek::review)) {
                life.spf.model.ModelOutput.console(()->loop.reflect(args[1]));
            }
            return;
        }
        if (args[0].equals("desktop")) {
            DesktopClient.run(args,dir);
            return;
        }
        if (args[0].equals("workbench")) {
            if (args.length != 2) throw new IllegalArgumentException("workbench 需要 1 个参数：<项目目录>，例如 workbench .");
            try (var web = new Workbench(dir,Path.of(args[1]),Path.of("workbench/dist"),0,new ModelProfiles(dir))) {
                System.out.println("http://127.0.0.1:" + web.port() + "/");
                new java.util.concurrent.CountDownLatch(1).await();
            }
            return;
        }
        if (args[0].equals("agent") || args[0].equals("agent-chat")) {
            runAgent(args, dir);
            return;
        }
        if (args[0].equals("tree")) {
            treeCommand(args, dir);
            return;
        }
        try (var runtime = new LifeTwinRuntime(dir)) {
            var memory = runtime.store();
            if (args[0].equals("identity")) { System.out.println(memory.identity()); return; }
            if (args[0].equals("capabilities")) {
                System.out.println("Project evidence recall, revision history, user correction, task checkpoints, session recovery. Verification: MemoryTest, ConversationTest. Cloud project Q&A: phase1 smoke test.");
                return;
            }
            if (args[0].equals("meeting-pack")) {
                if (args.length != 7) throw new IllegalArgumentException("meeting-pack <projectA> <projectB> <title> <ISO-offset-start> <ISO-offset-end> <new.zip>");
                MeetingPack.prepare(runtime,Path.of(args[1]),Path.of(args[2]),args[3],java.time.OffsetDateTime.parse(args[4]).toInstant(),
                    java.time.OffsetDateTime.parse(args[5]).toInstant(),Path.of(args[6]));
                return;
            }
            if (args[0].equals("calendar-draft")) {
                if (args.length != 5) throw new IllegalArgumentException("calendar-draft <new.ics> <title> <ISO-offset-start> <ISO-offset-end>");
                OfficeDrafts.calendar(Path.of(args[1]),args[2],java.time.OffsetDateTime.parse(args[3]).toInstant(),
                    java.time.OffsetDateTime.parse(args[4]).toInstant());
                return;
            }
            if (args[0].equals("team-cloud")) {
                if (args.length != 3) throw new IllegalArgumentException("team-cloud <projectA> <projectB>");
                System.out.println(runtime.coordinate(Path.of(args[1]),Path.of(args[2]),DeepSeek::review));
                return;
            }
            if (args[0].equals("review-docx")) {
                if (args.length != 4) throw new IllegalArgumentException("review-docx <projectA> <projectB> <new.docx>");
                OfficeDrafts.document(Path.of(args[3]),runtime.compare(Path.of(args[1]),Path.of(args[2])));
                return;
            }
            if (args[0].equals("queue")) {
                try (var queue = new ReviewQueue(dir)) {
                    if (args.length < 3) throw new IllegalArgumentException("queue add|run|status|cancel|drain ...");
                    switch (args[1]) {
                        case "add" -> {
                            if (args.length != 4) throw new IllegalArgumentException("queue add <projectA> <projectB>");
                            System.out.println(queue.enqueue(Path.of(args[2]),Path.of(args[3])));
                        }
                        case "run" -> System.out.println(queue.run(args[2]));
                        case "status" -> System.out.println(queue.status(args[2]));
                        case "retry" -> System.out.println(queue.retry(args[2]));
                        case "cancel" -> queue.cancel(args[2]);
                        case "drain" -> System.out.println(queue.drain(Integer.parseInt(args[2])));
                        default -> throw new IllegalArgumentException("Unknown queue operation");
                    }
                }
                return;
            }
            if (args.length < 2) throw new IllegalArgumentException("Project directory required");
            if (args[0].equals("persona") || args[0].equals("profile")) {
                String scope = args[0].equals("persona") ? "@identity" : "@profile";
                if (args[1].equals("show")) {
                    if (scope.equals("@identity")) System.out.println(CorePersona.TEXT);
                    System.out.print(memory.context(scope, 6000));
                } else if (args[1].equals("history") && args.length == 3) {
                    memory.history(scope,args[2]).forEach(f -> System.out.println(f.display()));
                } else if (args[1].equals("forget") && args.length == 3) {
                    memory.forget(scope,args[2]);
                } else if (args[1].equals("set") && args.length == 5) {
                    memory.append(scope,args[2],Integer.parseInt(args[3]),args[4],"local user","user-confirmed");
                } else throw new IllegalArgumentException("Use show or set <subject> <expectedVersion> <value>");
                return;
            }
            Path root = Path.of(args[1]).toRealPath();
            if (args[0].equals("move")) {
                memory.move(Path.of(args[2]).toAbsolutePath().normalize().toString(),root.toString());
                return;
            }
            if (args[0].equals("compare")) {
                if (args.length != 4) throw new IllegalArgumentException("compare <projectA> <projectB> <new-report.md>");
                String report = runtime.compare(root,Path.of(args[2]));
                Path output = Path.of(args[3]).toAbsolutePath();
                byte[] contents = report.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(contents));
                try {
                    Files.write(output, contents, StandardOpenOption.CREATE_NEW);
                } catch (FileAlreadyExistsException existing) {
                    if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) != contents.length
                        || !java.util.Arrays.equals(Files.readAllBytes(output), contents)) throw existing;
                }
                for (Path reviewed : List.of(root,Path.of(args[2]).toRealPath())) {
                    String scope = memory.projectScope(reviewed.toString());
                    memory.append(scope,"review/" + digest, memory.latest(scope,"review/" + digest)
                        .map(Memory.Fact::version).orElse(0),"Local project evidence reviewed; artifact SHA-256 " + digest,
                        output.normalize().toString(),"verified-review");
                }
                System.out.println(output);
                return;
            }
            String project = memory.projectScope(root.toString());
            switch (args[0]) {
                case "skill-publish" -> {
                    if (args.length != 6) throw new IllegalArgumentException("skill-publish <project> <name> <expectedVersion> <term> <relative/path:line>");
                    System.out.println(runtime.navigationSkills().publish(root,args[2],Integer.parseInt(args[3]),
                        new NavigationSkills.Rule(args[4],args[5])));
                }
                case "memories" -> runtime.layers().list(root,MemoryLayers.Layer.valueOf(args[2].toUpperCase(java.util.Locale.ROOT))).forEach(System.out::println);
                case "promise" -> {
                    if (args.length != 6) throw new IllegalArgumentException("promise <project> <name> <version> <ISO-offset-due> <action>");
                    System.out.println(runtime.layers().promise(root,args[2],Integer.parseInt(args[3]),
                        java.time.OffsetDateTime.parse(args[4]).toInstant(),args[5]));
                }
                case "fulfil" -> System.out.println(runtime.layers().complete(root,args[2],Integer.parseInt(args[3])));
                case "due" -> runtime.layers().due(root,args.length == 3 ? java.time.OffsetDateTime.parse(args[2]).toInstant() : java.time.Instant.now()).forEach(System.out::println);
                case "skill-run" -> runtime.navigationSkills().run(root,args[2]).forEach(System.out::println);
                case "skill-rollback" -> System.out.println(runtime.navigationSkills().rollback(root,args[2],
                    Integer.parseInt(args[3]),Integer.parseInt(args[4])));
                case "forget" -> memory.forget(project,args[2]);
                case "chat-cloud" -> {
                    if (args.length != 3) throw new IllegalArgumentException("chat-cloud <project> <session>");
                    System.out.println("DeepSeek | /exit 结束。当前项目证据、身份、用户资料与本会话最近对话将发往 DeepSeek。");
                    var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                    for (String line; (line = input.readLine()) != null && !line.equals("/exit"); ) {
                        if (!line.isBlank()) { String question=line; life.spf.model.ModelOutput.console(()->runtime.ask(root,args[2],question,DeepSeek::answer)); }
                    }
                }
                case "ask-cloud" -> life.spf.model.ModelOutput.console(()->runtime.ask(root,args[2],args[3],DeepSeek::answer));
                case "task" -> {
                    if (!Set.of("open","active","done","cancelled").contains(args[4]))
                        throw new IllegalArgumentException("Task state must be open, active, done or cancelled");
                    memory.append(project,"task/" + args[2],Integer.parseInt(args[3]),args[4] + ": " + args[5],"local user","task-checkpoint");
                }
                case "experience" -> memory.append(project,"experience/" + args[2],Integer.parseInt(args[3]),args[4],"local user","reported-experience");
                case "symbol" -> runtime.javaSymbols().lookup(root,args[2]).forEach(System.out::println);
                case "locate" -> {
                    if (args.length != 3) throw new IllegalArgumentException("locate <project> <text>");
                    runtime.locate(root,args[2]).forEach(System.out::println);
                }
                case "verify" -> {
                    if (args.length != 3) throw new IllegalArgumentException("verify <project> <subject>");
                    System.out.println(runtime.verify(root, args[2]));
                }
                case "capture" -> runtime.capture(root, args[2], Integer.parseInt(args[3]));
                case "recall" -> System.out.print(runtime.recall(root));
                case "correct" -> runtime.correct(root, args[2], Integer.parseInt(args[3]), args[4]);
                case "history" -> memory.history(project, args[2]).forEach(f -> System.out.println(f.display()));
                default -> {
                    // 内置命令都不认识时，问一遍渠道插件：`qq listen` 这类入口本来就该由插件提供。
                    if (extensionCommand(args, dir, runtime.store())) return;
                    throw new IllegalArgumentException(
                        "没有 " + args[0] + " 这个命令。想知道有哪些命令：lifetwin.ps1 help");
                }
            }
        }
    }

    /**
     * 把命令交给渠道插件（例如 `qq listen`）。
     *
     * <p>插件从当前目录的 `extensions/lib` 装载；接住了返回 true，本体就不再报「没有这个命令」。
     * 插件启动失败只记一条错误，不影响内置命令。
     */
    private static boolean extensionCommand(String[] args, Path data, Memory memory) throws Exception {
        return extensionCommand(args, data, memory, Path.of("extensions"));
    }

    /**
     * {@link #extensionCommand(String[], Path, Memory)} 的插件目录可指定版本：插件从哪个目录装载
     * 是一条独立的输入，用例要靠它证明「{@code qq} 真的被交给了插件」，而不必在仓库里造一个插件。
     */
    static boolean extensionCommand(String[] args, Path data, Memory memory, Path extensionsRoot) throws Exception {
        var extensions = life.spf.ext.Extensions.load(extensionsRoot);
        try {
            var registry = new life.spf.agent.ToolRegistry();
            String scope;
            try {
                scope = memory.projectScope(Path.of(".").toRealPath().toString());
            } catch (Exception unusable) {
                scope = memory.projectScope(data.toAbsolutePath().toString());
            }
            for (var extension : extensions.extensions()) {
                try {
                    // 数据根目录直接交给上下文：插件自己的目录由它按 namespace 派生，
                    // 收件表则和数据根绑在一起（见 CoreInbox）。
                    // 命令行这一路没有人可以问（没有审批通道），所以交给插件的是「谁来都否决」的门：
                    // 插件能问到的只有硬红线与永久禁止这两档，中间那一档由插件自己的确认流程负责。
                    extension.start(new CoreExtensionContext(extension.id(),
                        data, Path.of(".").toAbsolutePath(), scope, memory, registry, null,
                        new life.spf.agent.Gate(life.spf.agent.Gate.DENY_ALL)));
                    if (extension.command(args)) return true;
                } catch (Exception broken) {
                    System.getLogger("life.spf.LifeTwin").log(System.Logger.Level.WARNING,
                        "插件 " + extension.id() + " 未能处理该命令：" + broken);
                }
            }
            return false;
        } finally {
            extensions.close();
        }
    }

    /**
     * `tree ...`：工作树的命令行入口。
     *
     * <p>它只动数据目录里的运行记录（不碰项目文件、不发消息），所以不需要模型、也不需要风险门：
     * 真正有后果的动作仍然发生在各节点自己的工具调用里。这里给的是「看一眼 / 接着做 / 记结果」，
     * 读的是和工作台、智能体工具同一份记录——三处必须看到同一件事。
     */
    private static void treeCommand(String[] args, Path data) throws Exception {
        var trees = new TreeTools(data, Path.of(".").toAbsolutePath());
        if (args.length < 2 || args[1].equals("help") || args[1].equals("--help")) {
            System.out.print(treeUsage());
            return;
        }
        switch (args[1]) {
            case "list" -> System.out.print(trees.listText());
            case "show" -> System.out.print(trees.showText(treeNeed(args, 2, "任务编号")));
            case "open" -> System.out.print(trees.openText(treeNeed(args, 2, "任务编号")));
            case "next" -> System.out.print(trees.nextText(treeNeed(args, 2, "任务编号")));
            case "start" -> {
                String head = treeNeed(args, 2, "工作流名，或 --steps \"子目标;子目标\"");
                if (head.equals("--steps")) {
                    String raw = treeNeed(args, 3, "子目标清单（用分号隔开）");
                    var steps = new java.util.ArrayList<String>();
                    for (String part : raw.split("[;；\n]")) if (!part.isBlank()) steps.add(part.strip());
                    if (steps.isEmpty()) throw new IllegalArgumentException("--steps 后面没有有效的子目标");
                    String goal = treeJoin(args, 4);
                    System.out.print(trees.startText(goal.isBlank() ? steps.get(0) : goal, "", steps, ""));
                } else {
                    String goal = treeJoin(args, 3);
                    System.out.print(trees.startText(goal.isBlank() ? treeGoalOf(head) : goal, head,
                        java.util.List.of(), ""));
                }
            }
            case "done", "fail", "wait" -> System.out.print(trees.stepText(
                treeNeed(args, 2, "任务编号"), treeNeed(args, 3, "节点编号"), args[1], treeJoin(args, 4)));
            case "retry", "approve" -> System.out.print(trees.stepText(
                treeNeed(args, 2, "任务编号"), treeNeed(args, 3, "节点编号"), args[1], ""));
            case "drive" -> System.out.print(treeDrive(data, treeNeed(args, 2, "任务编号"),
                treeFlag(args, "--max-steps", life.spf.tree.TreeDriver.DEFAULT_MAX_STEPS),
                treeFlag(args, "--max-minutes", (int) life.spf.tree.TreeDriver.DEFAULT_MAX_WALL_CLOCK.toMinutes())));
            case "cancel" -> System.out.println(TreeTools.cancelText(
                new life.spf.tree.RunStore(data), treeNeed(args, 2, "任务编号")));
            default -> throw new IllegalArgumentException("tree 不认识子命令 " + args[1]
                + "。可用：list、show、open、next、start、done、fail、wait、retry、approve、drive、cancel。\n\n" + treeUsage());
        }
    }

    /**
     * `tree drive`：真的要动手，所以这里必须开一个智能体（模型 + 工具 + 风险门）。
     *
     * <p>为什么不像 list/next 那样只读文件：那些子命令只改运行记录，而 drive 的每一步是「让模型用
     * 这个节点声明的工具做完它」——工具在智能体手里，风险门也在那一侧。所以这一步贵，但它换来的是
     * 「不用人盯着敲 done」。没有模型/没有工具时 drive 会明确说清，不会假装推了一步。
     */
    private static String treeDrive(Path data, String taskId, int maxSteps, int maxMinutes) throws Exception {
        Path workspace = Path.of(".").toAbsolutePath();
        var profiles = new ModelProfiles(data);
        String modelId = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-v4-pro");
        // 驱动器自己带确认回调（永不代点头），所以这里给智能体的门不需要问人。
        try (var agent = LifeAgent.open(data, workspace, profiles, modelId,
                life.spf.agent.Gate.DENY_ALL, life.spf.agent.AgentLoop.Config.defaults(), Role.ASSISTANT)) {
            return new TreeTools(data, workspace, agent.treeDriver("命令行")).driveText(taskId, maxSteps, maxMinutes);
        }
    }

    /** 取一个 `--名字 值` 形式的整数开关；没给就用缺省值。 */
    private static int treeFlag(String[] args, String name, int fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (!args[i].equals(name)) continue;
            try {
                return Integer.parseInt(args[i + 1].strip());
            } catch (NumberFormatException bad) {
                throw new IllegalArgumentException(name + " 需要一个整数，收到：" + args[i + 1]);
            }
        }
        return fallback;
    }

    private static String treeUsage() {
        return """
            tree —— 跨天做的长任务（工作树运行记录）

              tree list                                  看所有运行：进度，以及为什么停在这里
              tree show <任务编号>                        看一条运行记录全文（每个节点的结论与流水）
              tree open <任务编号>                        崩溃恢复：把上次断在执行中的节点收回来
              tree next <任务编号>                        现在该做哪一步（带通过标准与幂等键）
              tree start <工作流名> [目标]                 按已有工作流（workflows/*.json）建树并开始
              tree start --steps "子目标;子目标" [目标]     直接给一串子目标
              tree start homework-loop [目标]             学习通作业回路：读待办→归一化→初稿→截止→交付留痕
              tree start qq-reply-loop [目标]             QQ 私信回复回路：收件→研判→起草→等你确认→发送→回流示例
              tree drive <任务编号> [--max-steps N] [--max-minutes M]
                                                         让它自己往前推：轮到哪一步就去问模型做完它，
                                                         需要你确认、失败或预算用完就停下并说明原因
              tree cancel <任务编号>                      叫停**本进程里**正在驱动的运行
                                                          （跨进程的停法是关窗口 / Ctrl-C：已完成的不会重做，
                                                          断在执行中的那一步下次 drive 会先被收回来）
              tree done <任务编号> <节点> [结论]           这一步做完了
              tree fail <任务编号> <节点> [原因]           这一步做不成，下游先停着
              tree wait <任务编号> <节点> [等什么]         停下等人确认或等材料
              tree retry <任务编号> <节点>                 把失败/崩过的节点放回可执行（自动尝试次数清零）
              tree approve <任务编号> <节点>               用户确认之后放行等待中的节点

            记录位置：<数据目录>/runs/<任务编号>.json（机器读）、同目录 .md（人读）。
            """;
    }

    private static String treeNeed(String[] args, int index, String what) {
        if (args.length <= index || args[index].isBlank())
            throw new IllegalArgumentException("tree " + args[1] + " 还需要 " + what);
        return args[index];
    }

    /** 从某个位置开始把剩下的参数拼成一句话（结论、目标里带空格都不怕）。 */
    private static String treeJoin(String[] args, int from) {
        if (args.length <= from) return "";
        return String.join(" ", java.util.Arrays.copyOfRange(args, from, args.length)).strip();
    }

    /** 没给目标时用工作流（或树）的说明当目标；查不到就退回名字本身，别让建树因为一句说明失败。 */
    private static String treeGoalOf(String workflow) {
        try {
            var declared = WorkflowLibrary.treeSpec(Path.of(".").toAbsolutePath(), workflow);
            if (declared != null && !declared.description().isBlank()) return declared.description();
            return WorkflowLibrary.catalog(Path.of(".").toAbsolutePath()).stream()
                .filter(spec -> spec.name().equals(workflow))
                .map(spec -> spec.description() == null || spec.description().isBlank()
                    ? spec.name() : spec.description())
                .findFirst().orElse(workflow);
        } catch (Exception unreadable) {
            return workflow;
        }
    }

    /** `agent <workspace> <question>` one-shot, or `agent-chat <workspace>` interactive. */
    private static void runAgent(String[] args, Path dataDirectory) throws Exception {
        if (args.length < 2)
            throw new IllegalArgumentException("agent 需要参数：agent <工作区> <问题>，或 agent-chat <工作区>");
        var rest = new java.util.ArrayList<>(java.util.Arrays.asList(args).subList(2, args.length));
        String roleId = "assistant";
        int flag = rest.indexOf("--role");
        if (flag >= 0) {
            if (flag + 1 >= rest.size()) throw new IllegalArgumentException("--role 需要一个角色 id");
            roleId = rest.get(flag + 1);
            rest.remove(flag + 1);
            rest.remove(flag);
        }
        // Headless runs cannot answer a prompt, so authority must be granted up front.
        boolean allowEverything = rest.remove("--yes") || rest.remove("-y");
        var preAuthorised = new java.util.LinkedHashSet<String>();
        int allowFlag = rest.indexOf("--allow");
        if (allowFlag >= 0) {
            if (allowFlag + 1 >= rest.size()) throw new IllegalArgumentException("--allow 需要一个逗号分隔的工具名列表");
            for (String name : rest.get(allowFlag + 1).split(","))
                if (!name.isBlank()) preAuthorised.add(name.strip());
            rest.remove(allowFlag + 1);
            rest.remove(allowFlag);
        }
        Path workspace = Path.of(args[1]).toRealPath();
        var profiles = new ModelProfiles(dataDirectory);
        String modelId = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-v4-pro");
        var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        Role role = LifeAgent.resolveRole(dataDirectory, roleId);
        life.spf.agent.Gate.Confirmer confirmer = allowEverything
            ? LifeAgent.allowAll()
            : preAuthorised.isEmpty()
                ? LifeAgent.consoleConfirmer(input, System.out)
                : LifeAgent.allowList(preAuthorised);
        try (var agent = LifeAgent.open(dataDirectory, workspace, profiles, modelId,
                confirmer, life.spf.agent.AgentLoop.Config.defaults(), role)) {
            agent.loop().listener(new life.spf.agent.AgentLoop.Listener() {
                @Override
                public void onStep(int step, int maxSteps) {
                    System.out.println("[第 " + step + "/" + maxSteps + " 步]");
                }

                @Override
                public void onToolCall(life.spf.model.ToolCall call, life.spf.agent.ToolSpec.Risk risk,
                                       String result) {
                    System.out.println("  ↳ " + call.name() + "（" + risk + "）");
                }
            });
            System.out.println("工作区：" + agent.workspace());
            System.out.println("角色：" + agent.role().name() + "（" + agent.role().id() + "）");
            System.out.println("可用工具：" + String.join("、", agent.tools().names()));
            if (args[0].equals("agent")) {
                if (rest.isEmpty()) throw new IllegalArgumentException("agent <workspace> <question>");
                String question = String.join(" ", rest);
                life.spf.model.ModelOutput.console(() -> agent.ask("cli", modelId, question).text());
                return;
            }
            System.out.println("输入问题开始，/exit 结束。\n");
            for (String line; (line = input.readLine()) != null && !line.equals("/exit"); ) {
                if (line.isBlank()) continue;
                String question = line;
                life.spf.model.ModelOutput.console(() -> agent.ask("cli", modelId, question).text());
                System.out.println();
            }
        }
    }
}
