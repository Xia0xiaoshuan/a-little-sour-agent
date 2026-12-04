package life.spf.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 错误信息必须能被用户看懂，否则"HTTP 400"等于没有信息。 */
class DeepSeekErrorTest {
    @Test void extractsTheProvidersOwnExplanation() {
        String body = "{\"error\":{\"message\":\"This model's maximum context length is 65536 tokens. "
            + "However, you requested 71234 tokens.\",\"type\":\"invalid_request_error\"}}";
        assertEquals("This model's maximum context length is 65536 tokens. However, you requested 71234 tokens.",
            DeepSeek.explain(body));
    }

    @Test void fallsBackToPlainTextAndBoundsIt() {
        assertEquals("gateway timeout", DeepSeek.explain("gateway timeout"));
        assertEquals("（服务端没有返回说明）", DeepSeek.explain(""));
        assertEquals("（服务端没有返回说明）", DeepSeek.explain(null));
        String huge = "x".repeat(1000);
        assertTrue(DeepSeek.explain(huge).length() <= 401);
    }

    @Test void recognisesOverflowWithoutMatchingOrdinaryFailures() {
        assertTrue(DeepSeek.looksLikeOverflow(
            "This model's maximum context length is 65536 tokens"));
        assertTrue(DeepSeek.looksLikeOverflow("context_length_exceeded"));
        assertTrue(DeepSeek.looksLikeOverflow("The prompt is too large for this model"));
        assertFalse(DeepSeek.looksLikeOverflow("invalid api key"));
        assertFalse(DeepSeek.looksLikeOverflow("HTTP 500"));
        assertFalse(DeepSeek.looksLikeOverflow(null));
    }
}
