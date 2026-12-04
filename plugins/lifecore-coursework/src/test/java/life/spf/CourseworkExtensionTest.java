package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Extension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the plugin against the same records written by the existing sync and draft endpoints. */
class CourseworkExtensionTest {
    @TempDir Path root;

    private ToolSpec tool(LifeTwinRuntime runtime, Path project) throws Exception {
        var extension = ServiceLoader.load(Extension.class).findFirst().orElseThrow();
        assertEquals("coursework", extension.id());
        var registry = new ToolRegistry();
        var memory = runtime.store();
        var scope = memory.projectScope(project.toRealPath().toString());
        extension.start(new CoreExtensionContext(extension.id(), root.resolve(extension.id()),
            project, scope, memory, registry, null));
        assertTrue(registry.find("coursework_submit").isEmpty());
        return registry.find("coursework_list").orElseThrow();
    }

    @Test
    void 作业清单能读出来并按未交过滤() throws Exception {
        Path project = root.resolve("p2");
        Files.createDirectories(project);
        try (var runtime = new LifeTwinRuntime(root.resolve("p2-data"))) {
            var coursework = new Coursework(runtime, project);
            coursework.save(new Coursework.Assignment("c1", "w1", "数据库原理",
                "实验一 建库", Instant.now().plusSeconds(86400).toString(), "要求", false), 0);
            coursework.save(new Coursework.Assignment("c1", "w2", "数据库原理",
                "作业2 查询", Instant.now().plusSeconds(172800).toString(), "要求", true), 0);
            coursework.save(new Coursework.Assignment("c2", "w3", "形势与政策",
                "客观题", Instant.now().plusSeconds(259200).toString(), "要求", false), 0);

            String id = "coursework/c1/w1";
            coursework.saveDraft(id, "草稿正文", 0);
            runtime.correct(project, "coursework/c9/w9", 0, "不属于作业的个人记忆");
            var list = tool(runtime, project);
            assertEquals(ToolSpec.Risk.AUTO, list.risk());

            String pending = list.execute("{}");
            assertTrue(pending.contains("实验一 建库"), pending);
            assertTrue(pending.contains("客观题"), pending);
            assertFalse(pending.contains("作业2 查询"), "默认不显示已交的：" + pending);
            assertTrue(pending.contains("未交"), pending);
            assertTrue(pending.contains("已有草稿"), pending);
            assertFalse(pending.contains("草稿正文"), pending);
            assertTrue(pending.indexOf("实验一 建库") < pending.indexOf("客观题"), pending);

            String all = list.execute("{\"pending_only\":false}");
            assertTrue(all.contains("作业2 查询"), all);
            assertTrue(all.contains("已交"), all);

            String onlyOne = list.execute("{\"course\":\"形势\"}");
            assertTrue(onlyOne.contains("客观题"), onlyOne);
            assertFalse(onlyOne.contains("实验一"), onlyOne);
        }
    }

    @Test
    void 没有截止时间时如实说明而不是悄悄省略() throws Exception {
        Path project = root.resolve("p2b");
        Files.createDirectories(project);
        try (var runtime = new LifeTwinRuntime(root.resolve("p2b-data"))) {
            var coursework = new Coursework(runtime, project);
            // due 为空：实测里学习通的作业列表和详情页都不公布这个字段
            coursework.save(new Coursework.Assignment("c1", "w1", "数据库原理",
                "实验一", "", "要求", false), 0);

            String reply = tool(runtime, project).execute("{}");

            assertFalse(reply.contains("截止 "), "没有 due 就不该编一个出来：" + reply);
            assertTrue(reply.contains("不公布"), "要说清这是平台没有，不是没读到：" + reply);
        }
    }

    @Test
    void 没有作业时给出干净的空状态并告诉怎么同步() throws Exception {
        Path project = root.resolve("p3");
        Files.createDirectories(project);
        try (var runtime = new LifeTwinRuntime(root.resolve("p3-data"))) {
            String reply = tool(runtime, project).execute("{}");
            assertTrue(reply.contains("没有"), reply);
            // 只说"没有"不够：要告诉用户怎么把数据弄进来
            assertTrue(reply.contains("Sync-Coursework"), "空状态应当给出同步办法：" + reply);
        }
    }
}
