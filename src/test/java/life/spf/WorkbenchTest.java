package life.spf;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class WorkbenchTest {
    @TempDir Path root;

    @Test void workspaceSelectionCanBeReadBackOverHttp() throws Exception {
        try (var web = new Workbench(root.resolve("db"), root, root, 0)) {
            String base = "http://127.0.0.1:" + web.port();
            var uri = URI.create(base + "/api/workspace");
            var json = new ObjectMapper();
            var client = HttpClient.newHttpClient();
            var post = HttpRequest.newBuilder(uri).header("Origin", base)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of("folder",root.toString())))).build();
            assertEquals(200, client.send(post,HttpResponse.BodyHandlers.ofString()).statusCode());
            var state = client.send(HttpRequest.newBuilder(uri).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200, state.statusCode());
            assertEquals(root.toRealPath(), Path.of(json.readTree(state.body()).path("folder").asText()).toRealPath());
        }
    }

    @Test void workflowCatalogReadsProjectSpecsWithoutExposingStepArguments() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        Path project = Files.createDirectory(root.resolve("project"));
        Files.writeString(assets.resolve("index.html"), "Workbench");
        Files.write(assets.resolve("flow.png"), new byte[] {1});
        try (var web = new Workbench(root.resolve("db"), project, assets, 0)) {
            String url = "http://127.0.0.1:" + web.port();
            var client = HttpClient.newHttpClient();
            var catalog = HttpRequest.newBuilder(URI.create(url + "/api/workflows")).build();
            assertEquals("[]", client.send(catalog, HttpResponse.BodyHandlers.ofString()).body());
            assertFalse(Files.exists(project.resolve("workflows")));

            Path workflows = Files.createDirectory(project.resolve("workflows"));
            Files.writeString(workflows.resolve("broken.json"), "{");
            Files.writeString(workflows.resolve("report.json"), """
                {"name":"weekly","description":"每周汇报","steps":[
                    {"tool":"open","arguments":"internal-id","rationale":"internal context"},
                    {"tool":"reply"}
                ]}
                """);
            var response = client.send(catalog, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("application/json; charset=utf-8", response.headers().firstValue("Content-Type").orElseThrow());
            var json = new ObjectMapper();
            assertEquals(json.readTree("""
                [{"name":"weekly","description":"每周汇报","steps":["open","reply"]}]
                """), json.readTree(response.body()));

            var image = client.send(HttpRequest.newBuilder(URI.create(url + "/flow.png")).build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(200, image.statusCode());
            assertEquals("image/png", image.headers().firstValue("Content-Type").orElseThrow());
        }
    }

    @Test void projectAndLookupAreLocalAndReadOnly() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        Path project = Files.createDirectory(root.resolve("game"));
        Files.writeString(assets.resolve("index.html"),"Workbench");
        Files.writeString(project.resolve("README.md"),"project entry");
        try (var web = new Workbench(root.resolve("db"),project,assets,0)) {
            String url = "http://127.0.0.1:" + web.port();
            var client = HttpClient.newHttpClient();
            var get = HttpRequest.newBuilder(URI.create(url+"/api/locate?q=entry"));
            var ok = client.send(get.GET().build(),HttpResponse.BodyHandlers.ofString());
            assertTrue(ok.body().contains("README.md:1"));
            assertEquals(403,client.send(get.header("Origin","https://other.example").build(),HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(200,client.send(HttpRequest.newBuilder(URI.create(url+"/")).build(),HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }
}
