package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Guard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ActionLoop 接上内核风险门之后：内核否决的步骤一步也跑不出去。
 *
 * <p>这些用例盯的是 {@code docs/架构落地-目标形态.md} §I5 记的那条旁路——{@code ActionLoop}
 * 原来从头到尾不引用 {@link Gate}，于是走它的动作（QQ 回复、固定汇报、工作区计划）只受本循环
 * 自己的 {@code Risk} 约束。用例分三种判定各写一条：DENY（永久禁止/硬红线）、
 * ASK（内核要人点头）、以及插件那一档单向端口（只会否决，不影响本循环的确认流程）。
 */
class ActionLoopGateTest {
    @TempDir Path root;

    @Test void aStepTheKernelForbidsNeverRunsEvenWhenTheLoopWouldRunItAutomatically() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        var ledger = new Ledger(root.resolve("ledger"), false);
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "run-command", args -> { calls.add(args); return "ran " + args; });
        // 本循环的政策把这一步判成 AUTO：没有门的时候它会直接跑。
        ActionLoop.RiskPolicy policy = tool -> ActionLoop.Risk.AUTO;

        try (var loop = new ActionLoop(data, tools, policy)
                .withGate(new Gate(Gate.ALLOW_ALL)).withLedger(ledger)) {
            var plan = loop.propose(project, "清掉构建产物",
                List.of(new ActionLoop.StepRequest("run-command", "rm -rf /", "清掉构建产物")));
            assertEquals("confirmed", loop.step(plan.id(), 0).state(), "本循环确实认为它可以自动执行");

            var vetoed = assertThrows(IllegalStateException.class, () -> loop.run(plan.id()));

            assertTrue(vetoed.getMessage().contains("硬红线"), vetoed.getMessage());
            assertTrue(calls.isEmpty(), "内核否决的步骤绝不能真的执行：" + calls);
            var step = loop.step(plan.id(), 0);
            assertEquals("failed", step.state(), "否决要落成「该做但没做成」，不是悄悄跳过");
            assertTrue(step.result().contains("硬红线"), step.result());
            assertEquals("failed", loop.plan(plan.id()).state());
            // 重跑不会把它捡回来执行（拒绝一次就永远不执行）。
            assertEquals("failed", loop.run(plan.id()).state(), "重跑直接返回已失败的结论");
            assertTrue(calls.isEmpty(), calls.toString());
        }

        String md = Files.readString(ledger.file());
        assertTrue(md.contains("refuse"), md);
        assertTrue(md.contains("决定方: gate"), "否决是门判的，不该记成人或掌握度：" + md);
    }

    @Test void theKernelToolTableDecidesTheTierNotTheLoopsOwnPolicy() throws Exception {
        Path data = root.resolve("db2");
        Path project = Files.createDirectory(root.resolve("proj2"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "transfer", args -> { calls.add(args); return "moved " + args; });
        // 内核工具表把这个工具声明成永久禁止；本循环自己的政策却认为它是 AUTO。
        var specs = new ToolRegistry();
        specs.add(ToolSpec.of("transfer").description("转账").risk(ToolSpec.Risk.FORBIDDEN)
            .handler(arguments -> "moved").build());

        try (var loop = new ActionLoop(data, tools, tool -> ActionLoop.Risk.AUTO)
                .withGate(new Gate(Gate.ALLOW_ALL), specs)) {
            var plan = loop.propose(project, "把这笔钱转出去",
                List.of(new ActionLoop.StepRequest("transfer", "500", "它自己决定的")));

            var vetoed = assertThrows(IllegalStateException.class, () -> loop.run(plan.id()));

            assertTrue(vetoed.getMessage().contains("永久禁止"), vetoed.getMessage());
            assertTrue(calls.isEmpty(), "两个风险系统打架时以内核为准：" + calls);
            assertEquals("failed", loop.step(plan.id(), 0).state());
        }
    }

    @Test void aConfirmationTheKernelAsksForCannotBeReplacedByTheLoopsOwnMastery() throws Exception {
        Path data = root.resolve("db3");
        Path project = Files.createDirectory(root.resolve("proj3"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "publish", args -> { calls.add(args); return "published " + args; });
        var specs = new ToolRegistry();
        specs.add(ToolSpec.of("publish").description("发布").risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> "published").build());
        // 掌握度阈值 1：人批准过一次之后，同类步骤在本循环里自确认（confirmed_by=mastery）。
        try (var loop = new ActionLoop(data, tools, tool -> ActionLoop.Risk.CONFIRM, 1)
                .withGate(new Gate(Gate.ALLOW_ALL), specs)) {

            // 第一次：真的有人确认过 → 内核要的那一次点头在场 → 执行。
            var first = loop.propose(project, "发布第一条",
                List.of(new ActionLoop.StepRequest("publish", "v1", "发版本", "publish-release")));
            loop.confirm(first.id(), 0);
            assertEquals("done", loop.run(first.id()).state());
            assertEquals(List.of("v1"), calls);

            // 第二次：本循环已经掌握这个场景，会自己确认（mastery），但内核仍然要人点头 → 不执行。
            var second = loop.propose(project, "发布第二条",
                List.of(new ActionLoop.StepRequest("publish", "v2", "发版本", "publish-release")));
            assertEquals("confirmed", loop.step(second.id(), 0).state(), "本循环自己确认了");
            assertEquals("mastery", loop.step(second.id(), 0).confirmedBy());
            var vetoed = assertThrows(IllegalStateException.class, () -> loop.run(second.id()));

            assertTrue(vetoed.getMessage().contains("人工确认"), vetoed.getMessage());
            assertEquals(List.of("v1"), calls, "掌握度自放行不能替内核那一次点头：" + calls);
        }
    }

    @Test void theNarrowGuardPortCanOnlyVetoAndLeavesTheLoopsOwnConfirmationAlone() throws Exception {
        Path data = root.resolve("db4");
        Path project = Files.createDirectory(root.resolve("proj4"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "reply-group", args -> { calls.add(args); return "sent"; },
            "reply-private", args -> { calls.add(args); return "sent"; });
        // 插件那一档：端口只带得动「否决/不否决」（{@code ExtensionContext#guard()}）。
        Guard host = (tool, arguments) -> tool.equals("reply-group") ? "内核不许可发群消息" : null;

        try (var loop = new ActionLoop(data, tools, tool -> ActionLoop.Risk.AUTO).withGuard(host)) {
            var plan = loop.propose(project, "回两条",
                List.of(new ActionLoop.StepRequest("reply-private", "12345|收到", "回一条"),
                    new ActionLoop.StepRequest("reply-group", "999|收到", "回一条")));

            var vetoed = assertThrows(IllegalStateException.class, () -> loop.run(plan.id()));

            assertTrue(vetoed.getMessage().contains("内核不许可"), vetoed.getMessage());
            assertEquals(List.of("12345|收到"), calls, "只放行内核没否决的那一条：" + calls);
        }
    }
}
