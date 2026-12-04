package life.spf;

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

final class DesktopClient {
    private static StdioMcpClientTransport connect(Path data) throws Exception {
        Path jar = Path.of(System.getenv().getOrDefault("LIFETWIN_MCP_JAR","desktop-mcp/target/desktop-mcp-0.1.0-SNAPSHOT.jar")).toRealPath();
        String root = System.getenv().getOrDefault("LIFETWIN_DESKTOP_ROOT",data.resolve("desktop-files").toString());
        String java = ProcessHandle.current().info().command().orElseThrow();
        var params = ServerParameters.builder(java).args("-jar",jar.toString())
            .addEnvVar("LIFETWIN_DESKTOP_ROOT",root).build();
        return StdioMcpClientTransport.builder(params).start();
    }

    static synchronized Path exportCoursework(Path data,Path project,Coursework.Entry entry) throws Exception {
        if (entry.draft().isBlank()) throw new IllegalArgumentException("请先保存作业初稿");
        String heading=entry.assignment().course()+" · "+entry.assignment().title();
        String identity=String.join("\n",project.toRealPath().toString(),entry.id(),heading,entry.draft());
        String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)),0,12);
        String label=entry.assignment().title().replaceAll("[^\\p{L}0-9_-]","_");
        if(label.length()>40) label=label.substring(0,40);
        String name="作业-"+label+"-"+digest;
        Path root=Path.of(System.getenv().getOrDefault("LIFETWIN_DESKTOP_ROOT",data.resolve("desktop-files").toString()));
        Path file=root.resolve(name+".docx");
        if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) return file;
        try(var transport=connect(data)) {
            var result=McpClient.sync(transport).roundTimeout(Duration.ofSeconds(45)).build()
                .tool("writeWordSection").arguments(Map.of("name",name,"heading",heading,"text",entry.draft())).call();
            if(Boolean.TRUE.equals(result.isError()) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Word MCP 未能创建文档");
        }
        return file;
    }

    static JsonNode readDocumentTool(Path data,String name,Map<String,Object> input) throws Exception {
        if (!Set.of("listDocuments","readOfficeDocument").contains(name)) throw new IllegalArgumentException();
        try (var transport = connect(data)) {
            var result = McpClient.sync(transport).roundTimeout(Duration.ofSeconds(30)).build().tool(name).arguments(input).call();
            boolean list = name.equals("listDocuments");
            if (Boolean.TRUE.equals(result.isError())) {
                if (list) throw new IOException("Desktop MCP could not list documents");
                throw new IllegalArgumentException("Desktop MCP rejected this document preview");
            }
            if (result.content().isEmpty() || !(result.content().getFirst() instanceof TextContent text))
                throw new IOException("Desktop MCP returned no document data");
            var payload = new ObjectMapper().readTree(text.text());
            if (payload == null || (list ? !payload.isArray() : !payload.isObject()))
                throw new IOException("Desktop MCP returned unexpected document data");
            return payload;
        }
    }

    static void run(String[] args, Path data) throws Exception {
        if (args.length < 2 || args.length > 4)
            throw new IllegalArgumentException("desktop list | desktop call <tool> <JSON arguments>");
        boolean list = args.length==2 && args[1].equals("list");
        boolean delegated = args.length==3 && args[1].equals("do-cloud");
        if (!list && !delegated && !(args.length==4 && args[1].equals("call"))) throw new IllegalArgumentException("Invalid desktop operation");
        var json = new ObjectMapper();
        try (var transport = connect(data)) {
            var client = McpClient.sync(transport).roundTimeout(Duration.ofSeconds(105)).build();
            if (list) {
                for (var tool : client.listTools().list().tools()) System.out.println(tool.name() + " - " + tool.description());
            } else {
                String name;
                Map<String,Object> input;
                if (delegated) {
                    Memory.checkText(args[2]);
                    var tools = client.listTools().list().tools();
                    var intent = json.readTree(life.spf.model.DeepSeek.desktopAction(json.writeValueAsString(tools),args[2]));
                    name = intent.path("name").asString("");
                    if (!intent.path("arguments").isObject() || tools.stream().noneMatch(t -> t.name().equals(name)))
                        throw new IllegalArgumentException("Requested operation needs clarification or is unsupported");
                    input = json.convertValue(intent.get("arguments"),new TypeReference<Map<String,Object>>(){});
                } else {
                    name = args[2];
                    input = json.readValue(args[3],new TypeReference<Map<String,Object>>(){});
                }
                var result = client.tool(name).arguments(input).call();
                if (Boolean.TRUE.equals(result.isError())) throw new IllegalStateException("Desktop tool failed: " + name);
                System.out.println(json.writeValueAsString(result.content()));
            }
        }
    }
}
