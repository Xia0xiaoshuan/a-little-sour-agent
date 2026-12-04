package life.spf;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 凭据拦截要拦得住真密钥，也要放过安全课作业里那些 SQL 注入样例。
 * 之前 {@code password = '1' OR '1'='1'} 会被判成凭据，导致整条作业存不进去。
 */
class CredentialCheckTest {

    @Test void sqlInjectionSamplesAreNotCredentials() {
        for (String sample : new String[]{
            "SELECT * FROM users WHERE username = 'admin' AND password = '1' OR '1'='1'",
            "1' OR '1'='1",
            "admin' --",
            "password='1'",
            "password = 'x'",
            "token: 'a'",
            "INSERT INTO logs (action) VALUES ('login')",
            // 存入时文本是 JSON 转义形态，引号前面带反斜杠——这条曾经被误判成密钥
            "tokenizer = Tokenizer(num_words=1000, oov_token=\\\"<OOV>\\\")",
            "oov_token=\\\"<OOV>\\\")",
        }) {
            assertDoesNotThrow(() -> Memory.checkText(sample), "不该拦：" + sample);
        }
    }

    @Test void realCredentialsAreStillCaught() {
        for (String secret : new String[]{
            "api_key=abcd1234efgh",
            "API-KEY: sk-abcdefghijklmnopqrst",
            "password=hunter2",
            "PASSWORD = \"s3cr3t-value\"",
            "token=ghp_abcdefghijklmnopqrstuvwxyz0123",
            "secret: 9f8e7d6c5b4a",
            "Authorization: Bearer abcdefghijklmnop",
            "-----BEGIN RSA PRIVATE KEY-----\n"
                + "MIIEowIBAAKCAQEA1a2b3c4d5e6f7g8h9i0jKlMnOpQrStUvWxYz0123456789abcdef",
            "sk-abcdefghijklmnopqrstuvwx",
        }) {
            assertThrows(IllegalArgumentException.class, () -> Memory.checkText(secret),
                "应该拦：" + secret);
        }
    }

    @Test void ordinaryProsePasses() {
        assertDoesNotThrow(() -> Memory.checkText(
            "实验报告要写清楚目的、环境、步骤、结果和排错，最后附上运行截图。"));
        assertDoesNotThrow(() -> Memory.checkText(""));
        assertDoesNotThrow(() -> Memory.checkText(null));
    }

    @Test void aRealDatabaseRedactsInsteadOfRefusing() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("cred");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            // 安全课作业正文能原样存
            assertDoesNotThrow(() -> memory.append("p", "hw",
                0, "1' OR '1'='1 是恒真注入", "coursework", "document"));
            // 真密钥不再让整条写库失败，而是把值隐去
            assertDoesNotThrow(() -> memory.append("p", "leak", 0,
                "password=hunter2 是测试口令", "user", "document"));
            String stored = memory.latest("p", "leak").orElseThrow().body();
            assertFalse(stored.contains("hunter2"), "口令值不该被存下来：" + stored);
            assertTrue(stored.contains("[已隐去]"), stored);
            assertTrue(stored.contains("password="), "键名要保留，否则看不懂发生了什么：" + stored);
        }
    }

    @Test void 隐去只动值不动键名和上下文() {
        assertEquals("api_key=[已隐去]",
            Memory.redact("api_key=abcd1234efgh"));
        assertEquals("{\"password\":\"[已隐去]\",\"user\":\"alice\"}",
            Memory.redact("{\"password\":\"s3cr3t-value\",\"user\":\"alice\"}"));
        assertEquals("Bearer [已隐去]",
            Memory.redact("Bearer abcdefghijklmnop"));
        assertEquals("[已隐去凭据]",
            Memory.redact("sk-abcdefghijklmnopqrstuvwx"));
        // 短值不是凭据，原样保留
        assertEquals("password='1'", Memory.redact("password='1'"));
        // 不含键名的普通文本一字不动
        String prose = "实验报告要写清楚目的、环境、步骤、结果和排错。";
        assertEquals(prose, Memory.redact(prose));
    }

    @Test void 读源码这类长文本走隐去而不是拒绝() throws Exception {
        // 实测里最痛的一次：智能体读自己的源码时，凭据守卫抛异常把整轮对话打死。
        // 源码里出现 password/token 这些词、甚至出现凭据示例，都是正常的。
        // 结论不是「让守卫更聪明」，而是「写库路径绝不抛异常」。
        String source = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/java/life/spf/Memory.java"));
        assertTrue(source.contains("password"), "前提：源码里确实有这些词");
        // revision.body 是 VARCHAR(4000)，取一段包含凭据示例的片段即可说明问题
        int at = source.indexOf("password");
        String snippet = source.substring(Math.max(0, at - 1200), Math.min(source.length(), at + 1200));

        var dir = java.nio.file.Files.createTempDirectory("src-redact");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            assertDoesNotThrow(() -> memory.append("p", "source", 0, snippet, "read_file", "document"),
                "读源码不该让整轮对话中断");
        }
    }
}
