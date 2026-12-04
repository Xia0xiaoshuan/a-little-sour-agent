package life.spf;

/**
 * The one workflow standard every LifeTwin domain (QQ messages, 学习通 coursework, future email/resume)
 * speaks. Each domain observes an item, judges it with its own deterministic rules, then maps the
 * verdict onto a single shared {@link Disposition} so downstream handling — mastery, ledger, the
 * workbench, and the risk gate — is identical regardless of domain.
 *
 * <p>Protocol (fixed): observe → decide a {@link Disposition} → act → record. The four dispositions
 * are the whole contract:
 * <ul>
 *   <li>{@code AUTO} — do it now: reversible, authorized, and mastered. Never for FORBIDDEN actions
 *       (QQ 发文件/加好友, 学习通 提交作业, 简历投递) — those stay human no matter the mastery.</li>
 *   <li>{@code DRAFT} — prepare the work and hold it for the user's one-click confirm (QQ 回复草稿,
 *       学习通 作业初稿). The model may write the draft; it may not send/submit it.</li>
 *   <li>{@code ESCALATE} — surface to the user with collected context; the assistant does not act
 *       (QQ 高后果/可能相关的提醒, 学习通 缺材料/需本人完成的作业).</li>
 *   <li>{@code DROP} — not relevant; ignore without bothering the user (QQ 噪音).</li>
 * </ul>
 */
public final class Workflow {
    public enum Disposition { AUTO, DRAFT, ESCALATE, DROP }

    /** A domain's decision expressed in the shared vocabulary. */
    public record Decision(Disposition disposition, String domain, String scenario, String reason) {}

    private Workflow() {}

    /** Map a coursework classification onto the shared disposition. DOABLE becomes DRAFT, never AUTO:
     * a draft is prepared locally but submission is always the user's manual step.
     */
    public static Decision fromAssignment(AssignmentClassifier.Verdict v, String scenario) {
        Disposition disp = v.tier() == AssignmentClassifier.Tier.DOABLE ? Disposition.DRAFT : Disposition.ESCALATE;
        return new Decision(disp, "coursework", scenario, v.reason());
    }
}
