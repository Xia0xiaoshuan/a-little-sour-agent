package life.spf;

import java.util.regex.Pattern;

/**
 * Screens a coursework assignment into whether the assistant can produce a usable text draft
 * ("能做") or genuinely cannot and should instead collect context for the user ("不能做").
 * Deterministic and model-free: pattern rules over the assignment's instructions, with a
 * human-readable reason stored alongside so the user can review every verdict.
 *
 * <p>The academic-integrity line is unchanged elsewhere: a DOABLE verdict only authorizes a local
 * draft, never a submission. BLOCKED never fabricates lab results or missing textbook content.
 */
public final class AssignmentClassifier {
    public enum Tier { DOABLE, BLOCKED }
    public record Verdict(Tier tier, String reason) {}

    // Only a question-type label with no actual content, e.g. "1. (简答题)" / "(其它)".
    private static final Pattern EMPTY_SHELL =
        Pattern.compile("^[\\s\\d.、，,]*(?:\\(|（)?(?:简答题|论述题|计算题|其它|其他|填空题|问答题|单选题|多选题)(?:\\)|）)?[\\s\\d分、，,]*$");
    // Needs a physical artifact the user must produce (photo, screenshot, signed upload, lab report).
    private static final Pattern NEEDS_UPLOAD =
        Pattern.compile("拍照|截图|以图片形式|图片形式提交|上传.{0,6}图|签上.{0,4}名字|实验报告|结果图片|效果图|手写");
    // References external material not included in the prompt (textbook page, "the paper above").
    private static final Pattern NEEDS_MATERIAL =
        Pattern.compile("第?\\s*\\d+\\s*页|课本|教材|上面这篇|上述论文|如下论文|参见附件|见附件");
    // An actual answerable directive — text the assistant can draft, even if a photo is also required.
    private static final Pattern ANSWERABLE =
        Pattern.compile("举|分析|简述|论述|阐述|描述|回答|说明|写出|写一|统计|比较|设计|计算|解释|证明|列举|谈谈|结合|编写|实现|画出");
    // Needs a forced environment the assistant has no access to (VM, range, cluster, specific tooling).
    // These are RECORDED for the user to run, never auto-attempted — real screenshots can't be fabricated.
    private static final Pattern NEEDS_ENV =
        Pattern.compile("虚拟机|VMware|VirtualBox|Kali|靶场|DVWA|渗透|集群|搭建.{0,6}服务器|部署.{0,6}服务器|逆向|破解|威胁建模|BurpSuite|Burp\\s*Suite|Wireshark|抓包|组网|实操");

    /** Classify one assignment by its instructions. */
    public Verdict classify(Coursework.Assignment a) {
        String t = a.instructions() == null ? "" : a.instructions().trim();
        if (t.isEmpty() || EMPTY_SHELL.matcher(t).matches())
            return new Verdict(Tier.BLOCKED, "题目内容为空或只有题型，缺少可作答的题干");
        if (NEEDS_MATERIAL.matcher(t).find())
            return new Verdict(Tier.BLOCKED, "引用了课本页码/外部材料原文，但题面未给出内容");
        if (NEEDS_ENV.matcher(t).find())
            return new Verdict(Tier.BLOCKED, "需强制环境(虚拟机/靶场/集群/专用工具)，已记录待你在真实环境完成并截图");
        // Pure upload-only task: wants an image/report and carries no answerable question text.
        if (NEEDS_UPLOAD.matcher(t).find() && !ANSWERABLE.matcher(t).find())
            return new Verdict(Tier.BLOCKED, "需本人真实实验过程/结果截图或拍照，无可代笔的文字部分");
        return new Verdict(Tier.DOABLE, "题面含可作答文字，可生成初稿");
    }
}
