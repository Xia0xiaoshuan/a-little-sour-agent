package life.spf.model;

import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.ObjectMapper;

/**
 * Routes visible model text to the current caller while accumulating the whole reply for storage.
 *
 * <p>{@link #collect} is the single SSE parser for every provider path: it accumulates streamed text,
 * streamed tool-call fragments (keyed by their {@code index}, because a single call arrives in pieces)
 * and the usage frame, and it reports an output-ceiling stop as {@code limited} instead of throwing so
 * an interrupted answer is still worth keeping.
 */
public final class ModelOutput implements AutoCloseable {
    private static final ThreadLocal<Consumer<String>> CURRENT = new ThreadLocal<>();
    private final Consumer<String> previous;

    public ModelOutput(Consumer<String> receive) {
        previous = CURRENT.get();
        CURRENT.set(receive);
    }

    public void close() {
        if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
    }

    /** A complete reply as parsed from one stream. */
    public record Segment(String text, boolean limited, List<ToolCall> toolCalls, Usage usage) {
        public Segment {
            text = text == null ? "" : text;
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            usage = usage == null ? Usage.NONE : usage;
        }

        public boolean toolCall() { return !toolCalls.isEmpty(); }

        public ChatReply reply() { return new ChatReply(text, toolCalls, usage, limited); }
    }

    public static void emit(String chunk) {
        var sink = CURRENT.get();
        if (sink != null) sink.accept(chunk);
    }

    public static Segment collect(BufferedReader input, boolean visible) throws IOException {
        var json = new ObjectMapper();
        var result = new StringBuilder();
        var calls = new TreeMap<Integer, ToolCallBuilder>();
        boolean seenText = false;
        Usage usage = Usage.NONE;
        for (String line; (line = input.readLine()) != null; ) {
            if (!line.startsWith("data:")) continue;
            String payload = line.substring(5).stripLeading();
            if (payload.equals("[DONE]")) return segment(result, false, calls, usage);
            var event = json.readTree(payload);
            if (event.has("error")) throw new IOException("模型流返回错误");
            usage = readUsage(event.path("usage"), usage);
            var choice = event.path("choices").path(0);
            var delta = choice.path("delta");
            readToolCalls(delta, calls);
            String chunk = delta.path("content").asText("");
            if (!chunk.isEmpty()) {
                result.append(chunk);
                if (visible) {
                    // Hold the first non-blank chunk back: it strips leading whitespace so a
                    // dedented first line does not indent the whole rendered answer.
                    if (seenText) emit(chunk);
                    else if (!chunk.isBlank()) {
                        emit(result.toString().stripLeading());
                        seenText = true;
                    }
                }
            }
            if ("length".equals(choice.path("finish_reason").asText("")))
                return segment(result, true, calls, usage);
        }
        throw new EOFException("模型流中断，请重试");
    }

    private static Segment segment(StringBuilder text, boolean limited,
                                   TreeMap<Integer, ToolCallBuilder> calls, Usage usage) {
        var out = new ArrayList<ToolCall>(calls.size());
        for (var builder : calls.values()) {
            String name = builder.name.toString().strip();
            if (name.isBlank()) continue;              // a fragment with no name is not callable
            out.add(new ToolCall(builder.id, name, builder.arguments.toString()));
        }
        return new Segment(text.toString(), limited, out, usage);
    }

    private static Usage readUsage(tools.jackson.databind.JsonNode node, Usage fallback) {
        if (!node.isObject()) return fallback;
        int prompt = node.path("prompt_tokens").asInt(fallback.promptTokens());
        int completion = node.path("completion_tokens").asInt(fallback.completionTokens());
        return new Usage(prompt, completion);
    }

    private static void readToolCalls(tools.jackson.databind.JsonNode delta, TreeMap<Integer, ToolCallBuilder> calls) {
        var streamed = delta.path("tool_calls");
        if (streamed.isArray()) {
            for (var item : streamed) {
                var builder = calls.computeIfAbsent(item.path("index").asInt(calls.size()), index -> new ToolCallBuilder());
                builder.absorb(item);
            }
        }
        var legacy = delta.path("function_call");
        if (legacy.isObject()) calls.computeIfAbsent(0, index -> new ToolCallBuilder()).absorbFunction(legacy);
    }

    /** Accumulates one tool call from streamed fragments: id once, name once, arguments in pieces. */
    private static final class ToolCallBuilder {
        private String id = "";
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        void absorb(tools.jackson.databind.JsonNode item) {
            String streamedId = item.path("id").asText("");
            if (!streamedId.isEmpty()) id = streamedId;
            var function = item.path("function");
            if (function.isObject()) absorbFunction(function);
        }

        void absorbFunction(tools.jackson.databind.JsonNode function) {
            String streamedName = function.path("name").asText("");
            if (!streamedName.isEmpty() && name.indexOf(streamedName) < 0) name.append(streamedName);
            arguments.append(function.path("arguments").asText(""));
        }
    }

    public static void console(java.util.concurrent.Callable<String> operation) throws Exception {
        boolean[] seen = {false};
        try (var scope = new ModelOutput(part -> { System.out.print(part); System.out.flush(); seen[0] = true; })) {
            String result = operation.call();
            if (!seen[0]) System.out.print(result);
            System.out.println();
        }
    }
}
