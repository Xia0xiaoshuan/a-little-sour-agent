package life.spf.model;

import com.sun.net.httpserver.HttpServer;
import life.spf.Workbench;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ModelProfilesTest {
    @TempDir Path data;

    @Test void validatesAndNormalizesRelayEndpoints() {
        assertEquals("https://relay.example/v1/chat/completions",
            ModelProfiles.endpoint(" https://relay.example/v1/ ").toString());
        assertEquals("http://[::1]:8123/v1/chat/completions",
            ModelProfiles.endpoint("http://[::1]:8123/v1/chat/completions").toString());
        assertThrows(IllegalArgumentException.class, () -> ModelProfiles.endpoint("http://relay.example/v1"));
        assertThrows(IllegalArgumentException.class, () -> ModelProfiles.endpoint("https://key@relay.example/v1"));
        assertThrows(IllegalArgumentException.class, () -> ModelProfiles.endpoint("https://relay.example/v1?key=secret"));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void persistsAndUsesProtectedKeyThroughWorkbench() throws Exception {
        var json = new ObjectMapper();
        var authorization = new AtomicReference<String>();
        var sentModel = new AtomicReference<String>();
        var relay = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        relay.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                sentModel.set(json.readTree(exchange.getRequestBody()).path("model").asText());
                byte[] body = """
                    data: {"choices":[{"delta":{"content":"Relay reply."},"finish_reason":null}]}

                    data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","text/event-stream");
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        relay.start();
        var client = HttpClient.newHttpClient();
        String key = "example-only-credential-6769";
        String id;
        Files.writeString(data.resolve("index.html"),"Workbench");
        try {
            try (var workbench = new Workbench(data,data,data,0,new ModelProfiles(data))) {
                var response = post(client,workbench,"/api/models",json.writeValueAsString(Map.of(
                    "label","My relay","baseUrl","http://127.0.0.1:"+relay.getAddress().getPort()+"/v1",
                    "model","vendor/test-model","apiKey",key)));
                assertEquals(200,response.statusCode(),response.body());
                assertFalse(response.body().contains(key));
                id = json.readTree(response.body()).path("id").asText();
                assertFalse(id.isBlank());
            }
            assertFalse(Files.readString(data.resolve("model-profiles").resolve(id+".json")).contains(key));
            try (var workbench = new Workbench(data,data,data,0,new ModelProfiles(data))) {
                var state = client.send(HttpRequest.newBuilder(uri(workbench,"/api/assistant")).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200,state.statusCode());
                assertTrue(state.body().contains(id));
                assertTrue(state.body().contains("My relay"));
                assertFalse(state.body().contains(key));
                var reply = post(client,workbench,"/api/chat",json.writeValueAsString(Map.of("model",id,"message","Hello")));
                assertEquals(200,reply.statusCode(),reply.body());
                assertEquals("Relay reply.",json.readTree(reply.body()).path("answer").asText());
            }
            assertEquals("Bearer "+key,authorization.get());
            assertEquals("vendor/test-model",sentModel.get());
        } finally {
            relay.stop(0);
        }
    }

    private static URI uri(Workbench workbench, String path) {
        return URI.create("http://127.0.0.1:"+workbench.port()+path);
    }

    private static HttpResponse<String> post(HttpClient client, Workbench workbench, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(workbench,path))
            .header("Origin",uri(workbench,"").toString()).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
}
