package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolResult;
import life.spf.agent.ToolSpec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Lets the agent actually look at a picture.
 *
 * <p>The image travels to the model as a content part in the same request, so a vision-capable model
 * reads it natively — no separate endpoint, no lossy text description to route through. Before sending,
 * the picture is decoded and, if it is larger than {@value #MAX_DIMENSION} pixels on the long edge,
 * scaled down: token cost grows with pixel count, and a 4000-pixel photo is pure waste.
 *
 * <p>Format support comes from the JDK's ImageIO, so PNG/JPEG/GIF/BMP work everywhere and WebP does
 * not. An unsupported file fails with a message that says so rather than pretending to have seen it.
 */
public final class VisionTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_INPUT_BYTES = 20L * 1024 * 1024;
    private static final int MAX_ENCODED_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DIMENSION = 1_568;
    private static final Map<String, String> MIME = Map.of(
        "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg",
        "gif", "image/gif", "bmp", "image/bmp");

    private final Workspace workspace;

    public VisionTools(Workspace workspace) { this.workspace = workspace; }

    public void registerInto(ToolRegistry registry) {
        registry.add(ToolSpec.of("read_image")
            .description("读取工作区里的一张图片并把图像本身交给模型查看（支持 png/jpg/gif/bmp）。"
                + "适合看截图、照片、设计稿、报错截图。返回图片尺寸等文字信息。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("path", "string", "工作区相对路径，例如 assets/shot.png"))))
            .risk(ToolSpec.Risk.AUTO)
            .maxResultChars(2_000)
            .imageHandler(this::readImage)
            .build());
    }

    private ToolResult readImage(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String raw = text(args, "path", "").strip();
        if (raw.isEmpty()) throw new IllegalArgumentException("需要图片路径");
        Path file = workspace.resolve(raw, false);
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("不是文件: " + workspace.display(file));
        long size = Files.size(file);
        if (size > MAX_INPUT_BYTES)
            throw new IllegalArgumentException("图片太大(" + size + " 字节)，上限 " + MAX_INPUT_BYTES);

        String extension = extensionOf(file);
        String sourceMime = MIME.get(extension);
        if (sourceMime == null)
            throw new IllegalArgumentException("不支持的图片格式: ." + extension
                + "（当前支持 png/jpg/jpeg/gif/bmp）");

        byte[] original = Files.readAllBytes(file);
        BufferedImage decoded;
        try (var stream = new ByteArrayInputStream(original)) {
            decoded = ImageIO.read(stream);
        }
        if (decoded == null)
            throw new IllegalArgumentException("无法解码这张图片（文件可能损坏，或不是真正的 ."
                + extension + " 文件）: " + workspace.display(file));

        boolean scaled = decoded.getWidth() > MAX_DIMENSION || decoded.getHeight() > MAX_DIMENSION;
        BufferedImage prepared = scaled ? shrink(decoded) : decoded;
        Encoded encoded = encode(prepared, sourceMime.equals("image/jpeg"));

        var note = new StringBuilder();
        note.append("已读取图片 ").append(workspace.display(file))
            .append("：原图 ").append(decoded.getWidth()).append("×").append(decoded.getHeight())
            .append("，发送 ").append(prepared.getWidth()).append("×").append(prepared.getHeight())
            .append("，").append(encoded.bytes().length / 1024).append(" KB（").append(encoded.mime()).append("）");
        if (scaled) note.append("，已等比缩小以节省上下文");
        note.append("。图像内容随本次请求一起发送给模型。");

        return ToolResult.of(note.toString(), new life.spf.model.ChatMessage.Image(encoded.mime(), encoded.bytes()));
    }

    private record Encoded(String mime, byte[] bytes) { }

    private static BufferedImage shrink(BufferedImage source) {
        double ratio = (double) MAX_DIMENSION / Math.max(source.getWidth(), source.getHeight());
        int width = Math.max(1, (int) Math.round(source.getWidth() * ratio));
        int height = Math.max(1, (int) Math.round(source.getHeight() * ratio));
        int type = source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        var target = new BufferedImage(width, height, type);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** JPEG for photographs (smaller for the same apparent quality), PNG whenever alpha matters. */
    private static Encoded encode(BufferedImage image, boolean preferJpeg) throws Exception {
        boolean alpha = image.getColorModel().hasAlpha();
        String mime = preferJpeg && !alpha ? "image/jpeg" : "image/png";
        byte[] bytes = write(image, mime, 0.85f);
        if (bytes.length > MAX_ENCODED_BYTES && mime.equals("image/jpeg"))
            bytes = write(image, mime, 0.6f);
        if (bytes.length > MAX_ENCODED_BYTES) {
            var smaller = shrinkTo(image, MAX_DIMENSION / 2);
            bytes = write(smaller, "image/jpeg", 0.7f);
        }
        if (bytes.length > MAX_ENCODED_BYTES)
            throw new IllegalArgumentException("图片压缩后仍然过大，请自行缩小后再读");
        return new Encoded(mime, bytes);
    }

    private static BufferedImage shrinkTo(BufferedImage source, int dimension) {
        double ratio = (double) dimension / Math.max(source.getWidth(), source.getHeight());
        int width = Math.max(1, (int) Math.round(source.getWidth() * ratio));
        int height = Math.max(1, (int) Math.round(source.getHeight() * ratio));
        var target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static byte[] write(BufferedImage image, String mime, float quality) throws Exception {
        var output = new ByteArrayOutputStream();
        if (mime.equals("image/png")) {
            ImageIO.write(image, "png", output);
            return output.toByteArray();
        }
        var writers = ImageIO.getImageWritersByMIMEType("image/jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(image, "png", output);
            return output.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(stream);
            ImageWriteParam params = writer.getDefaultWriteParam();
            if (params.canWriteCompressed()) {
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionQuality(quality);
            }
            var flattened = image.getColorModel().hasAlpha() ? flatten(image) : image;
            writer.write(null, new IIOImage(flattened, null, null), params);
        } finally {
            writer.dispose();
        }
        return output.toByteArray();
    }

    /** JPEG has no alpha channel; composite onto white so transparent areas do not turn black. */
    private static BufferedImage flatten(BufferedImage image) {
        var flat = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = flat.createGraphics();
        try {
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.drawImage(image, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return flat;
    }

    private static String extensionOf(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }
}
