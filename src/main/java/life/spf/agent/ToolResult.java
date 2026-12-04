package life.spf.agent;

import life.spf.model.ChatMessage;

import java.util.List;

/**
 * What a tool produced: always text, optionally images.
 *
 * <p>Text is required even for an image tool, because the transcript must stay valid for a text-only
 * model and because the loop needs something to truncate and spill. Images ride alongside as extra
 * content the model can actually see when it is vision-capable.
 */
public record ToolResult(String text, List<ChatMessage.Image> images, boolean succeeded) {
    public ToolResult {
        text = text == null ? "" : text;
        images = images == null ? List.of() : List.copyOf(images);
    }

    public ToolResult(String text, List<ChatMessage.Image> images) { this(text, images, true); }

    public static ToolResult of(String text) { return new ToolResult(text, List.of()); }

    public static ToolResult failed(String text) { return new ToolResult(text, List.of(), false); }

    public static ToolResult of(String text, ChatMessage.Image image) {
        return new ToolResult(text, List.of(image));
    }

    public boolean hasImages() { return !images.isEmpty(); }
}
