package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VisionToolsTest {
    @TempDir Path root;
    @TempDir Path trash;

    private ToolRegistry registry() throws Exception {
        var registry = new ToolRegistry();
        new VisionTools(new Workspace(root, trash)).registerInto(registry);
        return registry;
    }

    private Path png(String name, int width, int height) throws Exception {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.BLUE);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent() == null ? root : file.getParent());
        ImageIO.write(image, "png", file.toFile());
        return file;
    }

    @Test void readsAPngAndAttachesTheImageItself() throws Exception {
        png("shot.png", 640, 480);

        var result = registry().find("read_image").orElseThrow().result("{\"path\":\"shot.png\"}");

        assertTrue(result.hasImages(), "必须把图像本体交给模型");
        assertEquals("image/png", result.images().get(0).mediaType());
        assertTrue(result.text().contains("原图 640×480"), result.text());
        assertTrue(result.text().contains("shot.png"), result.text());
    }

    @Test void downscalesOversizedPhotosToSaveContext() throws Exception {
        png("huge.png", 4_000, 2_000);

        var result = registry().find("read_image").orElseThrow().result("{\"path\":\"huge.png\"}");

        assertTrue(result.text().contains("已等比缩小"), result.text());
        BufferedImage sent = ImageIO.read(new java.io.ByteArrayInputStream(result.images().get(0).data()));
        assertEquals(1_568, sent.getWidth());
        assertEquals(784, sent.getHeight());
    }

    @Test void unsupportedFormatIsRefusedHonestly() throws Exception {
        Files.writeString(root.resolve("notes.txt"), "not an image");

        var refused = assertThrows(IllegalArgumentException.class,
            () -> registry().find("read_image").orElseThrow().result("{\"path\":\"notes.txt\"}"));

        assertTrue(refused.getMessage().contains("不支持的图片格式"), refused.getMessage());
    }

    @Test void corruptImageIsReportedNotGuessed() throws Exception {
        Files.write(root.resolve("broken.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2});

        var refused = assertThrows(IllegalArgumentException.class,
            () -> registry().find("read_image").orElseThrow().result("{\"path\":\"broken.png\"}"));

        assertTrue(refused.getMessage().contains("无法解码"), refused.getMessage());
    }

    @Test void pathEscapeIsRejected() throws Exception {
        assertThrows(IllegalArgumentException.class,
            () -> registry().find("read_image").orElseThrow().result("{\"path\":\"../secret.png\"}"));
    }

    @Test void readingAnImageIsLowRisk() throws Exception {
        assertEquals(life.spf.agent.ToolSpec.Risk.AUTO,
            registry().find("read_image").orElseThrow().risk());
    }

    @Test void jpegStaysJpeg() throws Exception {
        var image = new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB);
        Path file = root.resolve("photo.jpg");
        ImageIO.write(image, "jpg", file.toFile());

        ToolResult result = registry().find("read_image").orElseThrow().result("{\"path\":\"photo.jpg\"}");

        assertEquals("image/jpeg", result.images().get(0).mediaType());
    }
}
