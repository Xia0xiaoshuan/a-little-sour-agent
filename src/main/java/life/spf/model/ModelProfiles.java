package life.spf.model;

import life.spf.Workbench;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Local OpenAI-compatible profiles. Only the Windows user who saved a key can decrypt it. */
public final class ModelProfiles implements Workbench.ChatModel, life.spf.model.ChatModel {
    private static final String PREFIX = "custom-";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory;

    record Profile(String label, String endpoint, String model, String protectedKey) {}

    public ModelProfiles(Path data) {
        directory = data.resolve("model-profiles");
    }

    @Override
    public String answer(String id, String evidence, String question) throws Exception {
        if (!id.startsWith(PREFIX)) return DeepSeek.chat(id,evidence,question);
        if (!id.matches("custom-[a-f0-9-]{36}") || !Files.isRegularFile(directory.resolve(id+".json")))
            throw new IllegalArgumentException("找不到所选的自定义模型。");
        var profile = read(directory.resolve(id+".json"));
        return DeepSeek.compatible(URI.create(profile.endpoint()),dpapi(profile.protectedKey(),false),
            profile.model(),evidence,question);
    }

    /** The agent contract: native tool calls and image content parts, custom or official. */
    @Override
    public ChatReply chat(String id, java.util.List<ChatMessage> messages,
                          java.util.List<ToolSchema> tools) throws Exception {
        if (!id.startsWith(PREFIX)) return new DeepSeek().chat(id, messages, tools);
        if (!id.matches("custom-[a-f0-9-]{36}") || !Files.isRegularFile(directory.resolve(id+".json")))
            throw new IllegalArgumentException("找不到所选的自定义模型。");
        var profile = read(directory.resolve(id+".json"));
        return DeepSeek.compatibleChat(URI.create(profile.endpoint()), dpapi(profile.protectedKey(),false),
            profile.model(), messages, tools);
    }

    @Override
    public Map<String,String> customModels() throws IOException {
        var models = new LinkedHashMap<String,String>();
        if (Files.notExists(directory)) return models;
        try (var files = Files.list(directory)) {
            for (var file : files.filter(path -> path.getFileName().toString().matches("custom-[a-f0-9-]{36}\\.json"))
                    .sorted().toList()) {
                String name = file.getFileName().toString();
                models.put(name.substring(0,name.length()-5),read(file).label());
            }
        }
        return models;
    }

    @Override
    public String addModel(String label, String baseUrl, String model, String apiKey) throws Exception {
        label = ModelProfileFields.required(label, "显示名称需要 1–80 个字符", 80);
        model = ModelProfileFields.required(model, "模型 ID 需要 1–200 个字符", 200);
        apiKey = ModelProfileFields.required(apiKey, "API Key 需要 1–1024 个字符", 1024);
        if (!apiKey.chars().allMatch(c -> c>=33 && c<=126))
            throw new IllegalArgumentException("请输入有效的显示名称、模型 ID 和 API Key。");
        URI endpoint = endpoint(baseUrl);
        var profile = new Profile(label,endpoint.toASCIIString(),model,dpapi(apiKey,true));
        Files.createDirectories(directory);
        String id = PREFIX+UUID.randomUUID();
        var pending = Files.createTempFile(directory,"pending-",".tmp");
        try {
            JSON.writeValue(pending.toFile(),profile);
            Files.move(pending,directory.resolve(id+".json"),StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
        return id;
    }

    static URI endpoint(String baseUrl) {
        try {
            URI base = URI.create(baseUrl.strip());
            String host = base.getHost();
            String scheme = base.getScheme();
            boolean loopback = "127.0.0.1".equals(host) || "[::1]".equals(host) || "localhost".equalsIgnoreCase(host);
            if (host != null && base.getUserInfo() == null && base.getQuery() == null && base.getFragment() == null
                    && base.getPort() != 0 && base.getPort() <= 65535
                    && ("https".equalsIgnoreCase(scheme) || (loopback && "http".equalsIgnoreCase(scheme)))) {
                String url = base.normalize().toASCIIString().replaceFirst("/+$","");
                return URI.create(url.endsWith("/chat/completions") ? url : url+"/chat/completions");
            }
        } catch (IllegalArgumentException invalid) {
            // A URI parser error can contain the original address.
        }
        throw new IllegalArgumentException("中转地址须使用 HTTPS，或使用本机回环 HTTP 地址，且不能包含凭据、查询参数或片段。");
    }

    private static Profile read(Path file) throws IOException {
        return JSON.readValue(file.toFile(),Profile.class);
    }

    private static String dpapi(String value, boolean protect) throws IOException, InterruptedException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null) throw new IllegalStateException("自定义模型密钥需要 Windows 用户密钥保护。");
        String powershell = Path.of(systemRoot,"System32","WindowsPowerShell","v1.0","powershell.exe").toString();
        String method = protect ? "Protect" : "Unprotect";
        String script = "$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; "
            +"$bytes=[Convert]::FromBase64String([Console]::In.ReadToEnd()); "
            +"$result=[Security.Cryptography.ProtectedData]::"+method
            +"($bytes,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser); "
            +"[Console]::Write([Convert]::ToBase64String($result))";
        var builder = new ProcessBuilder(powershell,"-NoProfile","-NonInteractive","-Command",script)
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("DEEPSEEK_API_KEY");
        builder.environment().remove("LIFETWIN_QQ_TOKEN");
        Process process = builder.start();
        try {
            try (var input = process.getOutputStream()) {
                String encoded = protect ? Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) : value;
                input.write(encoded.getBytes(StandardCharsets.US_ASCII));
            }
            if (!process.waitFor(15,TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IllegalStateException("无法访问当前 Windows 用户的模型密钥。");
            try (var output = process.getInputStream()) {
                String encoded = new String(output.readAllBytes(),StandardCharsets.US_ASCII);
                return protect ? encoded : new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8);
            }
        } finally {
            process.destroyForcibly();
        }
    }
}
