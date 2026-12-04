package life.spf;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 插件上下文的记忆操作和智能体共享同一套语义。
 *
 * <p>这些用例盯的是「插件写进去的东西，用户能不能在同一处看到」——插件记的事实必须进同一套记忆，
 * 否则用户会在两个地方看到两份互不相干的真相。
 */
class CoreExtensionContextTest {
    @TempDir Path root;

    private CoreExtensionContext context(Memory memory, String namespace, String scope, ToolRegistry registry) {
        return new CoreExtensionContext(namespace, root, root, scope, memory, registry, null);
    }

    @Test void rememberedFactsShareTheAgentsMemory() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("ctx"))) {
            var registry = new ToolRegistry();
            var facts = context(memory, "qq", "scope-1", registry).facts();

            assertEquals(1, facts.remember("qq/note/1", "群里问周五是否交材料", "document"));
            assertEquals(2, facts.remember("qq/note/1", "已确认周五交材料", "document"), "再写就是新版本");

            assertEquals("已确认周五交材料", facts.latest("qq/note/1").orElseThrow());
            assertEquals(1, memory.latest("scope-1", "qq/note/1").orElseThrow().version() == 2 ? 1 : 0,
                "版本要和本体一致");
            assertTrue(memory.latest("scope-1", "qq/note/1").orElseThrow().origin().startsWith("ext:"),
                "来源要标明来自哪个插件，出问题能追");
        }
    }

    @Test void recallFiltersByPrefixAndStaysInItsScope() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("scope"))) {
            var facts = context(memory, "qq", "scope-a", new ToolRegistry()).facts();
            facts.remember("qq/note/1", "第一条", "document");
            facts.remember("qq/note/2", "第二条", "document");
            facts.remember("other/1", "别的东西", "document");

            var hits = facts.recall("qq/");

            assertEquals(2, hits.size(), hits.toString());
            assertTrue(hits.get(0).contains("第一条"), hits.toString());

            var elsewhere = context(memory, "qq", "scope-b", new ToolRegistry()).facts();
            assertTrue(elsewhere.recall("qq/").isEmpty(), "换一个 scope 就该看不到——插件不能跨项目串数据");
        }
    }

    @Test void pluginToolsLandInTheSameRegistrySoTheGateStillApplies() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("tools"))) {
            var registry = new ToolRegistry();
            var context = context(memory, "qq", "scope", registry);

            context.registry().add(life.spf.agent.ToolSpec.of("plugin_echo").description("插件工具")
                .risk(life.spf.agent.ToolSpec.Risk.CONFIRM)
                .handler(arguments -> "ok").build());

            var spec = registry.find("plugin_echo").orElseThrow();
            assertEquals(life.spf.agent.ToolSpec.Risk.CONFIRM, spec.risk(),
                "风险级别由插件声明，判定权仍在本体");
            assertEquals(ToolRegistry.class, context.registry().getClass(), "插件拿到的是本体同一个注册表");
        }
    }

    @Test void inboxIsIdempotentAndSharedAcrossChannels() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("inbox"))) {
            var context = context(memory, "qq", "scope", new ToolRegistry());
            var inbox = context.inbox();
            String externalId = "msg-" + java.util.UUID.randomUUID();
            var message = new life.spf.ext.Inbox.Inbound("qq", externalId, "同学", "材料在哪",
                java.time.Instant.now(), life.spf.ext.Inbox.Kind.PRIVATE, false,
                life.spf.ext.Inbox.Mention.DIRECT);

            assertTrue(inbox.accept(message), "第一次收下");
            assertFalse(inbox.accept(message), "同一个 externalId 再投一次不能变成两条");

            var pending = inbox.pending("qq", 10);
            assertEquals(1, pending.size(), pending.toString());
            assertEquals("材料在哪", pending.get(0).message().body());

            inbox.mark("qq", externalId, life.spf.ext.Inbox.Status.HANDLED);
            assertTrue(inbox.pending("qq", 10).isEmpty(), "处理完就不该再待处理");

            var rejected = assertThrows(IllegalArgumentException.class,
                () -> inbox.mark("qq", externalId, life.spf.ext.Inbox.Status.PENDING));
            assertTrue(rejected.getMessage().contains("待处理"), rejected.getMessage());
        }
    }
    @Test void loggingNeverThrowsEvenWithNoConfig() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("log"))) {
            var context = context(memory, "hello", "scope", new ToolRegistry());
            assertDoesNotThrow(() -> context.info("插件启动"));
            assertDoesNotThrow(() -> context.warn("插件告警"));
        }
    }

    /**
     * 插件能拿到的风险门只有「否决/不否决」这一位——但它拿到的必须是内核真的那一道门。
     *
     * <p>这条用例盯的是 {@code docs/渠道抽离设计-QQ.md} §五第 2 条那句「插件越不了这条线」：
     * 插件拿不到 Gate 是对的，可它原来能绕开 Gate（{@code ActionLoop} 里一处 Gate 都没有）。
     * 现在内核把自己那道门的结论压成 {@link life.spf.ext.Guard} 交给它，硬红线因此穿透到插件侧，
     * 而中间那一档「要人确认」仍由插件自己的确认流程负责（不由这个端口否决）。
     */
    @Test void theGuardPortCarriesTheKernelsRefusalButNotItsWholeVerdict() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("guard"))) {
            var registry = new ToolRegistry();
            registry.add(life.spf.agent.ToolSpec.of("run_command").description("跑命令")
                .risk(life.spf.agent.ToolSpec.Risk.CONFIRM).handler(arguments -> "ok").build());
            var guarded = new CoreExtensionContext("qq", root, root, "scope", memory, registry, null,
                new life.spf.agent.Gate(life.spf.agent.Gate.ALLOW_ALL));

            var guard = guarded.guard();

            assertNull(guard.refuse("run_command", "{\"command\":\"echo hi\"}"),
                "中间那一档不算否决：插件自己的确认流程负责那一次点头");
            String denied = guard.refuse("run_command", "{\"command\":\"rm -rf /\"}");
            assertNotNull(denied, "硬红线必须穿透到插件拿到的这道门上");
            assertTrue(denied.contains("硬红线"), denied);

            // 没有风险门的上下文不否决任何东西（命令行与用例的现状），但也不假装自己有门。
            assertNull(context(memory, "qq", "scope", registry).guard().refuse("run_command", "{\"command\":\"rm -rf /\"}"));
        }
    }
}
