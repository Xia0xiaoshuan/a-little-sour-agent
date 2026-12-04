package life.spf;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AssignmentClassifierTest {
    private final AssignmentClassifier c = new AssignmentClassifier();

    private Coursework.Assignment a(String instructions) {
        return new Coursework.Assignment("c1", "w1", "课", "题", "", instructions, false);
    }

    @Test void doableWhenSubstantiveTextPresent() {
        assertEquals(AssignmentClassifier.Tier.DOABLE,
            c.classify(a("【第一章节】中国搞的到底是不是社会主义？错误观点为什么提出？如何用事实澄清？")).tier());
        // Programming experiment with real content is doable (draft the code/report).
        assertEquals(AssignmentClassifier.Tier.DOABLE,
            c.classify(a("使用jieba对论文分词，统计词频、关键词（20-30个）和词性分布，并比较两次结果差异。")).tier());
    }

    @Test void blockedWhenEmptyOrOnlyQuestionType() {
        assertEquals(AssignmentClassifier.Tier.BLOCKED, c.classify(a("")).tier());
        assertEquals(AssignmentClassifier.Tier.BLOCKED, c.classify(a("1. (简答题)")).tier());
        assertEquals(AssignmentClassifier.Tier.BLOCKED, c.classify(a("1. (其它)")).tier());
    }

    @Test void blockedWhenNeedsTextbookOrExternalMaterial() {
        assertEquals(AssignmentClassifier.Tier.BLOCKED,
            c.classify(a("完成123页第5题的1-6小题")).tier());
        assertEquals(AssignmentClassifier.Tier.BLOCKED,
            c.classify(a("使用jieba对上面这篇论文进行分词，统计词频。")).tier());
    }

    @Test void blockedWhenForcedEnvironmentNeeded() {
        // VM / range / cluster / reverse-engineering: record, never auto-attempt (screenshots can't be faked).
        for (String s : new String[]{
                "实验五 DVWA靶场搭建与BurpSuite工具的使用",
                "项目12部署DNS服务器，请大家提交实验报告",
                "在Kali虚拟机中完成渗透测试并截图",
                "实验二-软件逆向破解"}) {
            var v = c.classify(a(s));
            assertEquals(AssignmentClassifier.Tier.BLOCKED, v.tier(), s);
            assertTrue(v.reason().contains("强制环境"), v.reason());
        }
        // Pure code/writing tasks stay DOABLE (the agent can actually complete these).
        assertEquals(AssignmentClassifier.Tier.DOABLE,
            c.classify(a("搭建一个包含 Embedding 层和 LSTM 层的二分类模型，编写代码完成训练与预测。")).tier());
    }

    @Test void blockedWhenUploadOnly() {
        assertEquals(AssignmentClassifier.Tier.BLOCKED,
            c.classify(a("实验七实验报告，以图片形式提交")).tier());
        assertEquals(AssignmentClassifier.Tier.BLOCKED,
            c.classify(a("把完成的结果图片，签上自己的名字上传")).tier());
    }

    @Test void doableWhenTextPartExistsEvenIfPhotoAlsoNeeded() {
        // Has answerable text (give examples) though the diagram+photo is the user's manual step.
        assertEquals(AssignmentClassifier.Tier.DOABLE,
            c.classify(a("分别举一个生活中实体集间的一对一联系，一对多联系和多对多联系的例子，并画出实体 E-R图，拍照上传。")).tier());
    }
}
