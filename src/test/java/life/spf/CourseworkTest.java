package life.spf;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CourseworkTest {
    @Test void resyncAndDraftSurviveRestart(@TempDir Path project) throws Exception {
        Path db=project.resolve("data");
        var a=new Coursework.Assignment("c1","a1","数学","练习","2026-12-01T09:00:00Z","说明步骤",false);
        try(var runtime=new LifeTwinRuntime(db)){
            var work=new Coursework(runtime,project);
            var row=work.save(a,0);
            assertEquals(1,work.save(a,1).version());
            work.saveDraft(row.id(),"初稿",0);
            var updated=new Coursework.Assignment("c1","a1","数学","练习","2026-12-02T09:00:00Z","说明步骤",true);
            assertEquals(2,work.save(updated,1).version());
            assertThrows(IllegalStateException.class,()->work.save(a,1));
            assertThrows(IllegalStateException.class,()->work.saveDraft(row.id(),"旧修改",0));
        }
        try(var runtime=new LifeTwinRuntime(db)){
            var work=new Coursework(runtime,project);
            assertEquals(1,work.list().size());
            assertTrue(work.list().getFirst().assignment().done());
            assertEquals("初稿",work.list().getFirst().draft());
        }
    }

    @Test void generateUsesSavedAssignmentAndCurrentModel(@TempDir Path project) throws Exception {
        Path db = project.resolve("db");
        try (var runtime = new LifeTwinRuntime(db);
             var web = new Workbench(db,project,project,0,(model,context,question) -> {
                 assertEquals("test-model",model);
                 assertTrue(context.contains("写出推导"));
                 return "先整理条件，再列出推导步骤。";
             })) {
            var work = new Coursework(runtime,project);
            var row = work.save(new Coursework.Assignment("12","21","数学","练习","","写出推导",false),0);
            String origin = "http://127.0.0.1:" + web.port();
            var http = java.net.http.HttpClient.newHttpClient();
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(origin + "/api/coursework/generate"))
                .header("Origin",origin).header("Content-Type","application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                    "{\"id\":\"" + row.id() + "\",\"model\":\"test-model\"}")).build();
            var response = http.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode());
            assertTrue(response.body().contains("整理条件"));
            assertEquals("",work.entry(row.id()).draft());
        }
    }
}
