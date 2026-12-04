package life.spf.plugins.qq;

import life.spf.ActionLoop;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StandingReportRunnerTest {
    @TempDir Path root;

    @Test void dormHeadcountConfirmsThenGraduatesToAutonomous() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        // 项目作用域由本体给出；汇报规则的 scope 用固定字符串，项目路径仍然交给 ActionLoop。
        String scope = "scope-test";
        long dormGroup = 700123L;
        var sent = new ArrayList<String>();
        QQTools.Sender sender = (target, text, group) -> { sent.add((group ? "g" : "p") + ":" + target + ":" + text); return "r" + (sent.size()); };

        try (var reports = new StandingReport(data, scope);
             var loop = new ActionLoop(data, new QQTools(sender).registry(), QQTools.POLICY, 2)) {
            reports.configure("dorm-headcount", dormGroup, "人数|到齐", "501 寝室 4 人全到");
            var runner = new StandingReportRunner(reports, loop, project);

            // Day 1: trigger fires, waits for confirmation (not yet mastered).
            var d1 = runner.onGroupMessage(dormGroup, "各室长报一下今晚人数");
            assertEquals(StandingReportRunner.State.AWAITING_CONFIRMATION, d1.state());
            assertTrue(sent.isEmpty());
            runner.confirmAndSend(d1.planId());
            assertEquals(List.of("g:700123:501 寝室 4 人全到"), sent);

            // Day 2: confirm again → scenario reaches mastery threshold (2).
            var d2 = runner.onGroupMessage(dormGroup, "报一下人数");
            assertEquals(StandingReportRunner.State.AWAITING_CONFIRMATION, d2.state());
            runner.confirmAndSend(d2.planId());
            assertTrue(loop.mastery(project, "standing:dorm-headcount").autonomous());

            // Day 3: now autonomous — fires and sends with no confirmation step.
            var d3 = runner.onGroupMessage(dormGroup, "今晚到齐了吗");
            assertEquals(StandingReportRunner.State.SENT, d3.state());
            assertEquals(3, sent.size());
            assertEquals("g:700123:501 寝室 4 人全到", sent.get(2));

            // An unrelated group message does nothing.
            var none = runner.onGroupMessage(dormGroup, "几点熄灯");
            assertEquals(StandingReportRunner.State.NONE, none.state());
            assertEquals(3, sent.size());
        }
    }
}
