import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 画出三张 Chen 记法的 E-R 图（实体矩形、联系菱形、属性椭圆），输出 PNG。
 * 用法：java ErDiagram.java <输出目录>
 */
public final class ErDiagram {
    private static final int W = 1100, H = 620;
    private static final Color INK = new Color(0x1a, 0x1a, 0x1a);
    private static final Font ENTITY_FONT = new Font("Microsoft YaHei", Font.BOLD, 22);
    private static final Font SMALL = new Font("Microsoft YaHei", Font.PLAIN, 17);
    private static final Font NOTE = new Font("Microsoft YaHei", Font.PLAIN, 16);

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Files.createDirectories(out);

        oneToOne(out.resolve("er-1-一对一.png"));
        oneToMany(out.resolve("er-2-一对多.png"));
        manyToMany(out.resolve("er-3-多对多.png"));
        System.out.println("已生成 3 张 E-R 图到 " + out.toAbsolutePath());
    }

    // ---- 三张图 -----------------------------------------------------------------------------------

    /** 学生 —— 座位：一个学生只占一个座位，一个座位只坐一个学生。 */
    private static void oneToOne(Path file) throws Exception {
        var g = new Canvas("（一）一对一联系：学生与座位");
        // 先画连线，再用填白的形状盖住线头，线就自然终止在图形边界上。
        g.link(200, 300, 550, 300);
        g.link(550, 300, 900, 300);
        g.link(200, 300, 200, 140);
        g.link(200, 300, 95, 195);
        g.link(200, 300, 315, 195);
        g.link(900, 300, 900, 140);
        g.link(900, 300, 1005, 195);
        g.entity(200, 300, "学生");
        g.entity(900, 300, "座位");
        g.relation(550, 300, "就座");
        g.attribute(200, 110, "学号");
        g.attribute(95, 160, "姓名");
        g.attribute(315, 160, "专业");
        g.attribute(900, 110, "座位号");
        g.attribute(1005, 160, "位置");
        g.cardinality(340, 262, "1");
        g.cardinality(742, 262, "1");
        g.note("一个学生只能占一个座位，一个座位只能坐一个学生，两端都是 1。");
        g.save(file);
    }

    /** 班级 —— 学生：一个班有多名学生，一名学生只属于一个班。 */
    private static void oneToMany(Path file) throws Exception {
        var g = new Canvas("（二）一对多联系：班级与学生");
        g.link(200, 300, 550, 300);
        g.link(550, 300, 900, 300);
        g.link(200, 300, 200, 140);
        g.link(200, 300, 95, 195);
        g.link(200, 300, 315, 195);
        g.link(900, 300, 900, 140);
        g.link(900, 300, 1005, 195);
        g.entity(200, 300, "班级");
        g.entity(900, 300, "学生");
        g.relation(550, 300, "拥有");
        g.attribute(200, 110, "班级编号");
        g.attribute(95, 160, "班级名称");
        g.attribute(315, 160, "人数");
        g.attribute(900, 110, "学号");
        g.attribute(1005, 160, "姓名");
        g.cardinality(340, 262, "1");
        g.cardinality(738, 262, "n");
        g.note("一个班级拥有多名学生（n），一名学生只属于一个班级（1）。");
        g.save(file);
    }

    /** 学生 —— 课程：一名学生选多门课，一门课被多名学生选。 */
    private static void manyToMany(Path file) throws Exception {
        var g = new Canvas("（三）多对多联系：学生与课程");
        g.link(200, 300, 550, 300);
        g.link(550, 300, 900, 300);
        g.link(200, 300, 200, 140);
        g.link(200, 300, 95, 195);
        g.link(900, 300, 900, 140);
        g.link(900, 300, 1005, 195);
        g.link(550, 300, 550, 470);
        g.entity(200, 300, "学生");
        g.entity(900, 300, "课程");
        g.relation(550, 300, "选修");
        g.attribute(200, 110, "学号");
        g.attribute(95, 160, "姓名");
        g.attribute(900, 110, "课程号");
        g.attribute(1005, 160, "课程名");
        // 多对多联系自身常带属性，这是它区别于前两类的地方。
        g.attribute(550, 500, "成绩");
        g.cardinality(340, 262, "m");
        g.cardinality(738, 262, "n");
        g.note("一名学生选修多门课程（m），一门课程被多名学生选修（n）；成绩属于“选修”这一联系。");
        g.save(file);
    }

    // ---- 画布 -------------------------------------------------------------------------------------

    private static final class Canvas {
        private final BufferedImage image = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        private final Graphics2D g;
        private final String title;

        Canvas(String title) {
            this.title = title;
            g = image.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, W, H);
            g.setColor(INK);
            g.setFont(new Font("Microsoft YaHei", Font.BOLD, 26));
            drawCentered(title, 52);
        }

        void entity(int cx, int cy, String label) {
            int w = 180, h = 64;
            g.setColor(Color.WHITE);
            g.fillRect(cx - w / 2, cy - h / 2, w, h);
            g.setColor(INK);
            g.setStroke(new BasicStroke(2.2f));
            g.drawRect(cx - w / 2, cy - h / 2, w, h);
            g.setFont(ENTITY_FONT);
            drawAt(label, cx, cy + 8);
        }

        void relation(int cx, int cy, String label) {
            int w = 160, h = 110;
            var diamond = new Path2D.Double();
            diamond.moveTo(cx, cy - h / 2);
            diamond.lineTo(cx + w / 2, cy);
            diamond.lineTo(cx, cy + h / 2);
            diamond.lineTo(cx - w / 2, cy);
            diamond.closePath();
            g.setColor(Color.WHITE);
            g.fill(diamond);
            g.setColor(INK);
            g.setStroke(new BasicStroke(2.2f));
            g.draw(diamond);
            g.setFont(ENTITY_FONT);
            drawAt(label, cx, cy + 8);
        }

        void attribute(int cx, int cy, String label) {
            int w = 132, h = 52;
            g.setColor(Color.WHITE);
            g.fillOval(cx - w / 2, cy - h / 2, w, h);
            g.setColor(INK);
            g.setStroke(new BasicStroke(1.6f));
            g.drawOval(cx - w / 2, cy - h / 2, w, h);
            g.setFont(SMALL);
            drawAt(label, cx, cy + 6);
        }

        void link(int x1, int y1, int x2, int y2) {
            g.setColor(INK);
            g.setStroke(new BasicStroke(2.2f));
            g.draw(new Line2D.Double(x1, y1, x2, y2));
        }

        void ellipseLink(int fromX, int fromY, int toX, int toY) {
            g.setColor(INK);
            g.setStroke(new BasicStroke(1.6f));
            g.draw(new Line2D.Double(fromX, fromY, toX, toY));
        }

        void cardinality(int x, int y, String mark) {
            g.setFont(new Font("Times New Roman", Font.BOLD, 24));
            g.setColor(INK);
            FontMetrics metrics = g.getFontMetrics();
            g.drawString(mark, x - metrics.stringWidth(mark) / 2, y);
        }

        void note(String text) {
            g.setFont(NOTE);
            g.setColor(new Color(0x44, 0x44, 0x44));
            drawCentered(text, H - 46);
        }

        private void drawCentered(String text, int baseline) {
            FontMetrics metrics = g.getFontMetrics();
            int width = metrics.stringWidth(text);
            g.drawString(text, (W - width) / 2, baseline);
        }

        /** 按形状自己的中心画字——按画布居中会让所有标签挤在中间。 */
        private void drawAt(String text, int cx, int baseline) {
            FontMetrics metrics = g.getFontMetrics();
            g.drawString(text, cx - metrics.stringWidth(text) / 2, baseline);
        }

        void save(Path file) throws Exception {
            g.dispose();
            ImageIO.write(image, "png", file.toFile());
        }
    }
}
