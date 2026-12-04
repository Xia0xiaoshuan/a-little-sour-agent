package life.spf;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class AssistantTest {
    @TempDir Path root;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    private HttpResponse<String> request(Workbench server, String path, Map<String,String> body,
                                         String origin) throws Exception {
        String base = "http://127.0.0.1:" + server.port();
        var request = HttpRequest.newBuilder(URI.create(base + path));
        if (origin != null) request.header("Origin", origin.equals("same") ? base : origin);
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode read(Workbench server, String path, Map<String,String> body) throws Exception {
        var response = request(server, path, body, "same");
        assertTrue(response.statusCode() / 100 == 2, response::body);
        return json.readTree(response.body());
    }

    @Test void routesSelectedModelAndRestoresOnlyTheCurrentProjectsData() throws Exception {
        var data = root.resolve("db");
        var project = Files.createDirectory(root.resolve("project"));
        var other = Files.createDirectory(root.resolve("other"));
        var assets = Files.createDirectory(root.resolve("assets"));
        var calls = new ArrayList<String>();
        Workbench.ChatModel provider = (model, evidence, question) -> {
            calls.add(model + " " + question);
            return "Reply " + calls.size();
        };
        String second;
        try (var server = new Workbench(data, project, assets, 0, provider)) {
            var initial = read(server, "/api/assistant", null);
            assertEquals(0, initial.get("messages").size());
            assertEquals(0, initial.get("tasks").size());
            var models = initial.get("models");
            assertTrue(models.size() >= 2);
            String first = models.get(0).get("id").asText();
            second = models.get(1).get("id").asText();
            assertNotEquals(first, second);
            for (var model : List.of(first, second)) {
                var answer = read(server, "/api/chat", Map.of("model", model, "message", "Hello"));
                assertEquals(model, answer.get("model").asText());
                assertEquals("Reply " + calls.size(), answer.get("answer").asText());
            }
            assertEquals(List.of(first + " Hello", second + " Hello"), calls);
            var create = Map.of("title", "Review notes", "group", "future");
            for (String origin : Arrays.asList(null, "https://unrelated.example")) {
                assertEquals(403, request(server, "/api/tasks", create, origin).statusCode());
            }
            var task = read(server, "/api/tasks", create);
            assertEquals("planned", task.get("status").asText());
            read(server, "/api/tasks", Map.of("id", task.get("id").asText(), "status", "active"));
        }
        try (var server = new Workbench(data, other, assets, 0, provider)) {
            var state = read(server, "/api/assistant", null);
            assertTrue(state.get("tasks").isEmpty());
            assertTrue(state.get("messages").isEmpty());
        }
        try (var server = new Workbench(data, project, assets, 0, provider)) {
            var state = read(server, "/api/assistant", null);
            assertEquals(4, state.get("messages").size());
            var reply = state.get("messages").get(3);
            assertEquals("Reply 2", reply.get("content").asText());
            assertEquals(second, reply.get("model").asText());
            assertEquals("assistant", reply.get("role").asText());
            assertEquals(1, state.get("tasks").size());
            var task = state.get("tasks").get(0);
            assertEquals("Review notes", task.get("title").asText());
            assertEquals("active", task.get("status").asText());
            assertEquals("future", task.get("group").asText());
        }
    }
}
