package life.spf.model;

import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelOutputTest {
    private static BufferedReader stream(String s){return new BufferedReader(new StringReader(s));}
    @Test void lengthLimitPreservesLastChunkAndReportsIncompleteAnswer() throws Exception {
        var chunks = new ArrayList<String>();
        var frame = """
            data: {"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}
            data: [DONE]
            """;
        try (var output = new ModelOutput(chunks::add)) {
            var segment = ModelOutput.collect(stream(frame), true);
            assertEquals("partial", segment.text());
            assertTrue(segment.limited());
            assertFalse(segment.toolCall());
            assertEquals(List.of("partial"), chunks);
        }
    }
    @Test void separatesVisibleTextAndRequiresCompleteStream() throws Exception {
        String frames="""
            : keepalive
            data: {"choices":[{"delta":{"reasoning_content":"hidden"}}]}

            data: {"choices":[{"delta":{"content":"中文"}}]}

            data: {"choices":[{"delta":{"content":" 2 * 3"}}]}

            """;
        var visible=new ArrayList<String>();
        try(var scope=new ModelOutput(visible::add)){
            var segment=ModelOutput.collect(stream(frames+"data: [DONE]\n"),true);
            assertEquals("中文 2 * 3",segment.text());
            assertFalse(segment.limited());
            assertEquals(List.of("中文"," 2 * 3"),visible);
            ModelOutput.collect(stream(frames+"data: [DONE]\n"),false);
            assertEquals(2,visible.size());
            assertThrows(EOFException.class,()->ModelOutput.collect(stream(frames),false));
        }
    }
    @Test void reportsToolCallDeltasWithoutContent() throws Exception {
        var frames="""
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":""}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"path\\":\\"a.txt\\"}"}}]}}]}
            data: [DONE]
            """;
        var segment=ModelOutput.collect(stream(frames),true);
        assertTrue(segment.toolCall());
        assertEquals("",segment.text());
    }
}
