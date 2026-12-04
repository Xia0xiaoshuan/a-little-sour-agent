package life.spf.plugins.qq;

import life.spf.ActionLoop;
import life.spf.ext.Guard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 宿主（内核）否决的出站消息，一步也发不出去。
 *
 * <p>这条用例盯的是 {@code QQCommand} 里那三处 {@code new ActionLoop(...).withGuard(context.guard())}：
 * 插件自己驱动执行，所以内核的否决权必须挂在这条路上——原来它一处 {@code Gate} 都没有，
 * 于是「插件越不了这条线」并不成立（{@code docs/架构落地-目标形态.md} §I5）。
 *
 * <p>这里不跑整条 {@code qq reply} 命令（它要真的 NapCat token 与环境变量），
 * 而是按同样的形状装配：QQ 的工具表 + QQ 的风险档 + 宿主交出来的门。
 */
class QQGuardTest {
    @TempDir Path root;

    @Test void aGroupSendTheHostRefusesNeverReachesTheSender() throws Exception {
        var sent = new ArrayList<String>();
        QQTools.Sender sender = (target, text, group) -> { sent.add(target + "|" + text); return "ok"; };
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        // 宿主（内核风险门）在这一步上给出否决，原因原样带出来给用户看。
        Guard host = (tool, arguments) -> "内核不许可这条出站消息";

        try (var loop = new ActionLoop(data, new QQTools(sender).registry(), QQTools.POLICY, 1)
                .withGuard(host)) {
            var plan = loop.propose(project, "固定汇报",
                List.of(new ActionLoop.StepRequest("reply-group", "99999|本周进展", "每日固定汇报", "standing:weekly")));
            // 用户/掌握度这一侧认为可以发（直接发送的固定汇报就是这么确认的）。
            loop.confirm(plan.id(), 0);

            var vetoed = assertThrows(IllegalStateException.class, () -> loop.run(plan.id()));

            assertTrue(vetoed.getMessage().contains("内核不许可"), vetoed.getMessage());
            assertTrue(sent.isEmpty(), "内核否决之后一条都不许发出去：" + sent);
            assertEquals("failed", loop.step(plan.id(), 0).state());
            assertTrue(loop.step(plan.id(), 0).result().contains("内核不许可"),
                loop.step(plan.id(), 0).result());
        }
    }

    @Test void aSendTheKernelDoesNotVetoStillGoesThroughTheLoopsOwnConfirmation() throws Exception {
        var sent = new ArrayList<String>();
        QQTools.Sender sender = (target, text, group) -> { sent.add(target + "|" + text); return "ok"; };
        Path data = root.resolve("db2");
        Path project = Files.createDirectory(root.resolve("proj2"));

        try (var loop = new ActionLoop(data, new QQTools(sender).registry(), QQTools.POLICY, 1)
                .withGuard(Guard.NONE)) {
            var plan = loop.propose(project, "回一条私聊",
                List.of(new ActionLoop.StepRequest("reply-private", "12345|收到", "回复好友", "reply-private-friend")));
            assertEquals("proposed", loop.step(plan.id(), 0).state(), "没确认之前仍然要人等");
            loop.confirm(plan.id(), 0);

            assertEquals("done", loop.run(plan.id()).state());

            assertEquals(List.of("12345|收到"), sent);
        }
    }
}
