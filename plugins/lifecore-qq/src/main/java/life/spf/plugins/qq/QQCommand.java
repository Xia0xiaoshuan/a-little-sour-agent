package life.spf.plugins.qq;

import life.spf.ActionLoop;
import life.spf.TriggerEngine;
import life.spf.WorkflowLibrary;
import life.spf.ext.ExtensionContext;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * {@code qq ...} 命令组的实现：收消息、回一条、配固定汇报、确认待发汇报。
 *
 * <p>它是插件自己的命令行，本体只在「内置命令都认不出 {@code qq}」时把它转进来
 * （{@link Extension#command(String[])}）。所以这里不能出现本体的私有类型：
 * 记忆走 {@link ExtensionContext#facts()}，工具表走 {@link QQTools}，
 * 界面与工作台留在本体进程里——插件不替本体起服务。
 */
final class QQCommand {
    /**
     * 用户最常见的卡点：NapCat 还没跑起来，或者 token 没进环境变量。
     * 这里要把「为什么」和「怎么办」一次说清，而不是丢一句 Set LIFETWIN_QQ_TOKEN。
     */
    static final String MISSING_TOKEN_HINT = """
        QQ 功能需要一个 OneBot 实现（NapCat）在运行，并把它的 token 交给本程序。现在没读到 token。
        按顺序排查：
        1. 用启动器跑，它会自动从 NapCat 配置里读 token：
           .\\lifetwin.ps1 qq listen <项目目录>
        2. NapCat 还没装或没登录：先启动 NapCat 并扫码登录 QQ，再回到第 1 步。
        3. 想手动指定（NapCat 装在别处时）：
           $env:LIFETWIN_QQ_TOKEN = '在 NapCat 配置的 onebot11_<QQ号>.json 里，network.httpServers[0].token'
        4. 端口不是 3000 时再加：$env:LIFETWIN_QQ_API_PORT = '你的端口'
        只想看看自己有哪些作业、不必碰 QQ 的话，直接用工作台的「作业」页就行。""";

    private final ExtensionContext context;

    QQCommand(ExtensionContext context) {
        if (context == null) throw new IllegalArgumentException("QQ 命令需要内核上下文");
        this.context = context;
    }

    void run(String[] args) throws Exception {
        String token = System.getenv("LIFETWIN_QQ_TOKEN");
        if (token == null || token.isBlank()) throw new IllegalArgumentException(MISSING_TOKEN_HINT);

        // Configure a standing report: qq report <project> <scenario> <groupId> <trigger> <template> [--auto]
        if ((args.length == 7 || (args.length == 8 && args[7].equals("--auto"))) && args[1].equals("report")) {
            boolean autoSend = args.length == 8;
            // 存储 owner 由内核交出（原来这里自己开一条到同一个 H2 文件的连接）。
            try (var reports = new StandingReport(context.database(), context.scope())) {
                reports.configure(args[3], parseQqId(args[4]), args[5], args[6], autoSend);
                System.out.println("已配置固定汇报 " + args[3] + " @群" + args[4] + (autoSend ? "（直接发送）" : "（确认后发送）"));
            }
            return;
        }

        // Confirm a pending standing report so it sends (and builds mastery): qq confirm <project> <planId>
        if (args.length == 4 && args[1].equals("confirm")) {
            Path project = Path.of(args[2]).toRealPath();
            try (var reports = new StandingReport(context.database(), context.scope())) {
                // 内核风险门接在这里：插件自己驱动 ActionLoop，所以必须把内核的否决权带上
                // （原来这条路完全不引用 Gate，硬红线与「永久禁止」在这条路上不生效）。
                var loop = new ActionLoop(context.database(), new QQTools(sender(token)).registry(),
                    QQTools.POLICY).withGuard(context.guard());
                var runner = new StandingReportRunner(reports, loop, project);
                var out = runner.confirmAndSend(args[3]);
                System.out.println("已发送: " + out.detail());
            }
            return;
        }

        boolean withWorkbench = args.length == 5 && args[4].equals("--workbench");
        if ((args.length == 4 || withWorkbench) && args[1].equals("listen")) {
            Path project = Path.of(args[2]).toRealPath();
            if (withWorkbench)
                // 图形界面归本体：插件只提供事件入口和路由，不代本体起服务。
                System.out.println("提示：工作台由本体进程打开；插件只负责监听与收件。");
            try (var reports = new StandingReport(context.database(), context.scope())) {
                var loop = new ActionLoop(context.database(), new QQTools(sender(token)).registry(),
                    QQTools.POLICY).withGuard(context.guard());
                // 收件走内核端口：同一张表只有内核一个 writer，插件不再自己建表、自己写。
                var workflow = new MessageWorkflow(context.facts(), context.scope(), context.inbox());
                var runner = new StandingReportRunner(reports, loop, project);
                var router = new GroupMessageRouter(reports, new MessageTriage(context.facts(), context.scope()));
                // Pluggable workflows: install any spec files in <project>/workflows so a dropped-in
                // file grants a capability without a rebuild. Human-authored and agent-captured alike.
                var triggers = new TriggerEngine(loop, project);
                try {
                    var library = new WorkflowLibrary(loop, project);
                    var installed = library.installAll(project);
                    if (!installed.isEmpty()) System.out.println("已装载可插拔工作流: " + installed);
                    var armed = triggers.armAll(library);
                    if (!armed.isEmpty()) System.out.println("已武装自动触发: " + armed);
                } catch (Exception bad) {
                    context.warn("工作流装载失败: " + bad.getMessage());
                }
                try (var receiver = new OneBotHttpReceiver(Integer.parseInt(args[3]), token, Set.of(), event -> {
                    try {
                        var in = event.inbound();
                        if (event.groupId() != null) {
                            var stored = new MessageInbox.Stored("qq", in.id(), in.sender(), in.body(), in.at(),
                                "pending", in.kind(), in.dnd(), in.mention());
                            var decision = router.route(event.groupId(), stored);
                            switch (decision.action()) {
                                case AUTO_REPORT -> {
                                    var outcome = runner.onGroupMessage(event.groupId(), in.body());
                                    if (outcome.state() == StandingReportRunner.State.AWAITING_CONFIRMATION)
                                        System.out.println("固定汇报待确认 (" + outcome.scenario() + ") → qq confirm " + project + " " + outcome.planId());
                                    else System.out.println("固定汇报已自动发送: " + outcome.scenario());
                                    return;
                                }
                                case IGNORE -> { return; } // noise: drop, do not disturb
                                case DRAFT_REPLY -> System.out.println("群消息可回复，已记为待办待你确认: " + decision.reason());
                                case REMIND -> System.out.println("群消息提醒你亲自处理: " + decision.reason());
                            }
                        }
                        // General trigger engine: fire any pluggable workflow whose condition matches
                        // this message. Risk/mastery gates still apply (FORBIDDEN never fires).
                        try {
                            var fired = triggers.observe(event.groupId() != null ? "qq-group" : "qq-private", in.body());
                            switch (fired.state()) {
                                case DONE -> System.out.println("自动触发工作流已执行: " + fired.workflow());
                                case AWAITING_CONFIRMATION -> System.out.println("自动触发工作流待确认 (" + fired.workflow() + "): " + fired.detail());
                                case FAILED -> System.out.println("自动触发工作流失败 (" + fired.workflow() + "): " + fired.detail());
                                case NO_MATCH -> { /* nothing armed matched this message */ }
                            }
                        } catch (Exception triggerFail) {
                            context.warn("触发工作流出错: " + triggerFail.getMessage());
                        }
                        workflow.process("qq", () -> List.of(in));
                    } catch (Exception failure) {
                        throw new IllegalStateException("QQ ingestion failed", failure);
                    }
                })) {
                    System.out.println("QQ event endpoint http://127.0.0.1:" + receiver.port() + "/");
                    new CountDownLatch(1).await();
                }
            }
            return;
        }
        if (args.length == 6 && args[1].equals("reply")) {
            String tool = switch (args[3]) {
                case "private" -> "reply-private";
                case "group" -> "reply-group";
                default -> throw new IllegalArgumentException(
                    "第三个参数只能是 private（私聊）或 group（群聊），收到的是：" + args[3]);
            };
            long target = parseQqId(args[4]);
            var sender = sender(token);
            // 出站这一步同样过内核的门：插件越不了一条它自己撤不掉的线。
            try (var loop = new ActionLoop(context.database(), new QQTools(sender).registry(),
                    QQTools.POLICY).withGuard(context.guard())) {
                var step = new ActionLoop.StepRequest(tool, target + "|" + args[5], "Operator requested reply", tool + "-" + target);
                var plan = loop.propose(Path.of(args[2]), "QQ reply", List.of(step));
                if ("proposed".equals(loop.step(plan.id(), 0).state())) loop.confirm(plan.id(), 0);
                var result = loop.run(plan.id());
                if (!"done".equals(result.state())) throw new IllegalStateException("Reply failed: " + plan.id());
                System.out.println(loop.step(plan.id(), 0).result());
            }
            return;
        }
        throw new IllegalArgumentException("""
            qq 命令这么用（<...> 是必填，[...] 可省略）：
              qq listen <项目目录> [端口] [--workbench]   收消息；--workbench 由本体打开工作台
              qq reply <项目目录> private|group <QQ号或群号> <内容>   直接回一条
              qq report <项目目录> <场景> <群号> <触发正则> <模板> [--auto]
              qq confirm <项目目录> <计划id>             确认并发送一条待发的固定汇报

            只是想像刷微博一样看最近的 QQ 消息，用工作台的「消息」页更省事，不需要跑监听。""");
    }
    /** QQ 号/群号解析：说清是哪个参数不对，别丢一句 For input string。 */
    private static long parseQqId(String raw) {
        try {
            long id = Long.parseLong(raw.strip());
            if (id <= 0) throw new NumberFormatException();
            return id;
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("QQ 号或群号必须是正整数，收到的是：" + raw);
        }
    }

    private static OneBotSender sender(String token) {
        return new OneBotSender("http://127.0.0.1:" + Integer.parseInt(
            System.getenv().getOrDefault("LIFETWIN_QQ_API_PORT", "3000")), token);
    }
}
