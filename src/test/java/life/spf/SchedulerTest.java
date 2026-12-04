package life.spf;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Unattended work is only as safe as its tool whitelist, so that is what these tests pin down. */
class SchedulerTest {
    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            calls.incrementAndGet();
            return replies.isEmpty() ? ChatReply.of("（无脚本）") : replies.poll();
        }

        String lastToolResult() {
            for (int i = requests.size() - 1; i >= 0; i--) {
                for (var message : requests.get(i))
                    if (message.role() == ChatMessage.Role.TOOL) return message.text();
            }
            return null;
        }
    }

    @Test void jobsPersistWithANextRunAndCanBePaused(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel();
        try (var scheduler = new Scheduler(data, workspace, model, "deepseek-v4-flash")) {
            var job = scheduler.add("仓库巡检", "检查仓库状态并报告", "researcher", null,
                60, null, List.of());

            assertNotNull(job.nextRun(), "新建任务应算出下次运行时间");
            assertTrue(job.nextRun().isAfter(Instant.now().minusSeconds(1)));
            assertEquals(1, scheduler.all().size());
            assertTrue(job.id().startsWith("job-") || job.id().contains("-"), job.id());

            var paused = scheduler.pause(job.id(), false);
            assertFalse(paused.enabled());
            assertNull(paused.nextRun(), "暂停后不再排期");

            var resumed = scheduler.pause(job.id(), true);
            assertTrue(resumed.enabled());
            assertNotNull(resumed.nextRun());
        }

        // A second scheduler over the same data directory sees the job: it is durable, not in memory.
        try (var reopened = new Scheduler(data, workspace, model, "deepseek-v4-flash")) {
            assertEquals(1, reopened.all().size());
            assertEquals("仓库巡检", reopened.all().get(0).name());
        }
    }

    @Test void aJobWithoutWhitelistedToolsCannotRunCommands(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel()
            .then(new ChatReply("", List.of(new ToolCall("c1", "run_command",
                "{\"command\":\"echo should-not-run\"}")), new Usage(40, 4), false))
            .then(ChatReply.of("命令被拒绝，未执行。"));
        try (var scheduler = new Scheduler(data, workspace, model, "deepseek-v4-flash")) {
            var job = scheduler.add("夜间构建", "跑一次构建", "coder", null, 60, null, List.of());

            String result = scheduler.runNow(job.id());

            assertEquals("命令被拒绝，未执行。", result);
            var toolResult = model.lastToolResult();
            assertNotNull(toolResult);
            assertTrue(toolResult.contains("用户拒绝"), "未列入白名单的写操作必须被拒绝：" + toolResult);
            assertFalse(toolResult.contains("should-not-run"), "被拒绝时命令不得真的执行：" + toolResult);
        }
    }

    @Test void aWhitelistedToolIsAllowedUnattended(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel()
            .then(new ChatReply("", List.of(new ToolCall("c1", "run_command",
                "{\"command\":\"echo scheduled-ok\"}")), new Usage(40, 4), false))
            .then(ChatReply.of("已执行。"));
        try (var scheduler = new Scheduler(data, workspace, model, "deepseek-v4-flash")) {
            var job = scheduler.add("允许跑命令", "跑一次命令", "coder", null, 60, null,
                List.of("run_command"));

            scheduler.runNow(job.id());

            var toolResult = model.lastToolResult();
            assertNotNull(toolResult);
            assertTrue(toolResult.contains("exit=0"), toolResult);
            assertTrue(toolResult.contains("scheduled-ok"), toolResult);
        }
    }

    @Test void theOutcomeIsRecordedOnTheJob(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("一切正常，无需处理。"));
        try (var scheduler = new Scheduler(data, workspace, model, "deepseek-v4-flash")) {
            var job = scheduler.add("每日汇报", "总结今天的进展", "assistant", null, 0, "09:00", List.of());
            assertEquals("09:00", job.dailyAt());
            assertNotNull(job.nextRun(), "每天固定时间也要算出下次运行");

            scheduler.runNow(job.id());

            var stored = scheduler.find(job.id()).orElseThrow();
            assertNotNull(stored.lastRun());
            assertTrue(stored.lastResult().contains("一切正常"), stored.lastResult());
        }
    }

    @Test void aJobNeedsAScheduleAndAPrompt(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel();
        try (var scheduler = new Scheduler(data, workspace, model, "m")) {
            assertThrows(IllegalArgumentException.class,
                () -> scheduler.add("x", "有活干", "assistant", null, 0, null, List.of()));
            assertThrows(IllegalArgumentException.class,
                () -> scheduler.add("x", "", "assistant", null, 30, null, List.of()));
            assertThrows(IllegalArgumentException.class, () -> scheduler.runNow("nope"));
        }
    }

    @Test void delegationIsExposedToRolesThatMayUseIt(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", life.spf.agent.Gate.ALLOW_ALL)) {
            assertTrue(agent.allTools().names().contains("delegate"));
            assertTrue(agent.tools().names().contains("schedule_manage"), "助理可管理定时任务");
            assertNotNull(agent.scheduler(), "需要有调度器实例");
        }
    }
}
