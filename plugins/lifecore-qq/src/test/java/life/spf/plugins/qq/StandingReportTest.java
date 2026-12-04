package life.spf.plugins.qq;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StandingReportTest {
    @TempDir Path root;

    @Test void matchesTriggerInConfiguredGroupOnlyAndRespectsDisable() throws Exception {
        Path data = root.resolve("db");
        // 项目作用域由本体给出，这里用固定值代替原来的项目路径。
        String scope = "scope-test";
        try (var reports = new StandingReport(data, scope)) {
            long dormGroup = 700123L;
            reports.configure("dorm-headcount", dormGroup, "人数|到齐|报.{0,3}人", "501 寝室 4 人全到");

            // Trigger message in the right group → match with the template.
            var hit = reports.match(dormGroup, "各室长报一下今晚人数");
            assertTrue(hit.isPresent());
            assertEquals("dorm-headcount", hit.get().scenario());
            assertEquals("501 寝室 4 人全到", hit.get().template());
            assertEquals(dormGroup, hit.get().groupId());

            // Same trigger text but a different group → no match (isolation).
            assertTrue(reports.match(999L, "各室长报一下今晚人数").isEmpty());
            // Right group but unrelated chatter → no match.
            assertTrue(reports.match(dormGroup, "今晚几点熄灯").isEmpty());

            // Disable stops matching.
            reports.disable("dorm-headcount");
            assertTrue(reports.match(dormGroup, "报一下今晚人数").isEmpty());

            // Re-configuring re-enables and can change the template.
            reports.configure("dorm-headcount", dormGroup, "人数|到齐", "501 寝室今晚全员在寝");
            assertEquals("501 寝室今晚全员在寝", reports.match(dormGroup, "到齐了吗").get().template());

            // Validation.
            assertThrows(IllegalArgumentException.class, () -> reports.configure("x", 0, "a", "b"));
            assertThrows(IllegalArgumentException.class, () -> reports.configure("x", 1, "(", "b"));
        }

        // Config persists across restart.
        try (var reports = new StandingReport(data, scope)) {
            assertEquals(1, reports.rules().size());
            assertTrue(reports.match(700123L, "人数").isPresent());
        }
    }

    @Test void autoSendFlagIsStoredAndSurfacedOnMatch() throws Exception {
        Path data = root.resolve("d2");
        // 项目作用域由本体给出，这里用固定值代替原来的项目路径。
        String scope = "scope-test";
        try (var reports = new StandingReport(data, scope)) {
            reports.configure("late-return", 100000001L, "汇报晚归", "2321a齐了", true);
            var m = reports.match(100000001L, "@全体成员 汇报晚归").orElseThrow();
            assertEquals("2321a齐了", m.template());
            assertTrue(m.autoSend());
            // Confirm-first default stays false when not opted in.
            reports.configure("confirm-one", 5L, "报数", "ok");
            assertFalse(reports.match(5L, "报数").orElseThrow().autoSend());
        }
    }
}
