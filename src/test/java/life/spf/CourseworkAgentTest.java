package life.spf;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CourseworkAgentTest {
    @Test void workerImportsOncePreservesDraftAndRestoresSchedule(@TempDir Path project) throws Exception {
        Path db=project.resolve("db");
        var calls=new AtomicInteger();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        CourseworkAgent.Source source=(course, sink)->{
            entered.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            sink.accept("""
                {"assignment":{"courseId":"c1","workId":"w1","course":"数学","title":"导数","due":"","instructions":"求导","done":false}}
                """);
            sink.accept("{\"course\":\"数学\"}");
        };
        try(var runtime=new LifeTwinRuntime(db)){
            var store=new Coursework(runtime,project);
            try(var worker=new CourseworkAgent(store,(m,e,q)->{calls.incrementAndGet();return "步骤";},source)){
                worker.configure(new CourseworkAgent.Settings("数学",6,true,"deepseek-v4-flash"));
                worker.start();
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertTrue(worker.start().running());
                release.countDown();
                await(worker);
                var row=store.list().getFirst();
                store.saveDraft(row.id(),"我的改稿",row.draftVersion());
                worker.start();
                await(worker);
                assertEquals(1,calls.get());
                assertEquals("我的改稿",store.list().getFirst().draft());
                assertEquals(1,store.list().getFirst().version());
            }
            try(var restored=new CourseworkAgent(store,(m,e,q)->"",source)){
                assertEquals(6,restored.status().settings().hours());
                assertFalse(restored.status().last().isBlank());
                assertFalse(restored.status().next().isBlank());
                restored.configure(new CourseworkAgent.Settings("数学",0,false,"deepseek-v4-flash"));
                assertTrue(restored.status().next().isEmpty());
            }
        }
    }

    @Test void dueScheduleRunsWithoutAnInteractiveRequest(@TempDir Path project) throws Exception {
        var called=new CountDownLatch(1);
        try(var runtime=new LifeTwinRuntime(project.resolve("db"));
            var agent=new CourseworkAgent(new Coursework(runtime,project),(m,e,q)->"",
                (course,sink)->{called.countDown();sink.accept("{\"warning\":\"登录已失效\"}");})){
            agent.configure(new CourseworkAgent.Settings("测试课",1,false,"deepseek-v4-flash"));
            assertTrue(called.await(8,TimeUnit.SECONDS));
            await(agent);
            assertTrue(agent.status().result().contains("登录已失效"));
        }
    }
    private static void await(CourseworkAgent agent) throws InterruptedException {
        for(int i=0;i<200 && agent.status().running();i++) Thread.sleep(25);
        assertFalse(agent.status().running());
    }
}
