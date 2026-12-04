package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Guard;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * Durable plan/execute/record loop. A plan is an ordered list of steps; each step names a tool,
 * carries a rationale and a risk tier, and advances through its own lifecycle. Reversible
 * {@code AUTO} steps run without asking; {@code CONFIRM} steps wait for an explicit human
 * confirmation; {@code FORBIDDEN} steps are rejected when the plan is proposed. Every executed
 * step is written to episodic memory as an audit trail, and execution resumes safely after a
 * restart because state lives in the shared H2 store.
 *
 * <p>存储不再自己开：连接、锁、事务边界都来自 {@link Store}。原来这里开着第二条连接到同一个 H2 文件，
 * 自己翻 {@code autoCommit} 执行事务——同一个库上有两个 owner，谁也保护不了谁。
 * 现在每次 {@code autoCommit} 翻转都在 owner 的监视器里（{@link Store#transaction}），
 * 别的线程的写入不会再被混进这次提交或回滚。
 *
 * <p>风险门也不再可以绕开：这个类过去从头到尾不引用 {@link Gate}，于是 QQ 回复、固定汇报、
 * 工作区计划这些走它的动作只受本循环自己的 {@code Risk} 约束，硬红线和「永久禁止」都不生效
 * （{@code docs/架构落地-目标形态.md} §I5 记的就是这条旁路）。现在用 {@link #withGate} /
 * {@link #withGuard} 接上内核的门之后，**每一步执行前先过门**：内核否决的步骤绝不执行，
 * 而且不是悄悄跳过——它被判成失败、原因落库、台账另记一条 {@code refuse}。
 * 没接门的调用方（用例、没有内核进程的入口）行为与原来完全一致。
 */
public final class ActionLoop implements AutoCloseable {
    public enum Risk { AUTO, CONFIRM, FORBIDDEN }

    /** A single tool the loop may invoke. The result string is recorded verbatim in the audit trail. */
    @FunctionalInterface
    public interface Tool {
        String run(String arguments) throws Exception;
    }

    /** Classifies a tool name into a risk tier. Unknown tools are treated as FORBIDDEN. */
    @FunctionalInterface
    public interface RiskPolicy {
        Risk tierOf(String tool);
    }

    public record StepRequest(String tool, String arguments, String rationale, String scenario) {
        public StepRequest(String tool, String arguments, String rationale) { this(tool, arguments, rationale, null); }
    }
    public record Step(int seq, String tool, String arguments, String rationale, Risk risk,
                       String state, String result, String scenario, String confirmedBy) {}
    public record Plan(String id, String project, String goal, String state) {}
    /** A scenario's learning state. {@code autonomous} means its CONFIRM steps now self-confirm. */
    public record Mastery(String scenario, int streak, int approvals, int corrections, int threshold, boolean autonomous) {}

    private static final int DEFAULT_THRESHOLD = 3;

    private final life.spf.ext.Store store;
    private final Memory memory;
    private final boolean ownsStore;
    private final Map<String,Tool> tools;
    private final RiskPolicy policy;
    private final int threshold;
    @FunctionalInterface
    public interface Reflector {
        String review(String evidence, String question) throws Exception;
    }

    private Reflector reflector;
    public ActionLoop withReflector(Reflector model) { reflector = model; return this; }
    private Ledger ledger;
    private boolean autoCapture = true; // generalize mastered scenarios into reusable workflows

    /**
     * 本循环对内核风险门的唯一问法：这一步内核否决吗。
     *
     * <p>只做一次判定、只回一句原因，没有任何「把它放回来」的入口——判定权不在本类手里。
     * 返回 null 表示内核不否决；非 null 就是拒绝原因（原样给用户与台账看）。
     */
    @FunctionalInterface
    private interface StepGuard {
        String refuse(Step step) throws Exception;
    }

    /**
     * 内核风险门。null 表示「这个调用方没有门」——此时每一步的行为与加门之前**完全一致**
     * （用例、没有内核进程的入口都走这一档，不能因为加了门就改变它们的行为）。
     */
    private StepGuard guard;

    /** 共享 owner：生产路径用的构造。 */
    public ActionLoop(life.spf.ext.Store store, Map<String,Tool> tools, RiskPolicy policy) {
        this(store, tools, policy, DEFAULT_THRESHOLD, false);
    }

    /** 共享 owner，指定掌握度阈值。 */
    public ActionLoop(life.spf.ext.Store store, Map<String,Tool> tools, RiskPolicy policy, int masteryThreshold) {
        this(store, tools, policy, masteryThreshold, false);
    }

    /** 自己开一个 owner（命令行与既有测试用）。 */
    public ActionLoop(Path data, Map<String,Tool> tools, RiskPolicy policy) throws Exception {
        this(openFor(data, DEFAULT_THRESHOLD), tools, policy, DEFAULT_THRESHOLD, true);
    }

    /** 自己开一个 owner，指定掌握度阈值。 */
    public ActionLoop(Path data, Map<String,Tool> tools, RiskPolicy policy, int masteryThreshold) throws Exception {
        this(openFor(data, masteryThreshold), tools, policy, masteryThreshold, true);
    }

    /** 先检查参数再开连接：否则一次「阈值不合法」会顺手漏掉一条连接。 */
    private static Store openFor(Path data, int masteryThreshold) throws Exception {
        if (masteryThreshold < 1) throw new IllegalArgumentException("Mastery threshold must be >= 1");
        return Store.open(data);
    }

    private ActionLoop(life.spf.ext.Store store, Map<String,Tool> tools, RiskPolicy policy, int masteryThreshold,
                       boolean ownsStore) {
        if (masteryThreshold < 1) throw new IllegalArgumentException("Mastery threshold must be >= 1");
        this.store = store;
        this.memory = new Memory(store);
        this.ownsStore = ownsStore;
        this.tools = Map.copyOf(tools);
        this.policy = policy;
        this.threshold = masteryThreshold;
    }

    /** Propose a plan. Any step whose tool is FORBIDDEN rejects the whole plan before anything persists. */
    public Plan propose(Path project, String goal, List<StepRequest> steps) throws Exception {
        if (goal == null || goal.isBlank() || goal.length() > 2000) throw new IllegalArgumentException("Provide a goal (1..2000 chars)");
        if (steps == null || steps.isEmpty() || steps.size() > 50) throw new IllegalArgumentException("A plan needs 1..50 steps");
        String scope = memory.projectScope(project.toRealPath().toString());
        var tiers = new ArrayList<Risk>();
        for (var step : steps) {
            if (step.tool() == null || step.tool().isBlank() || !tools.containsKey(step.tool()))
                throw new IllegalArgumentException("Unknown tool: " + (step.tool() == null ? "" : step.tool()));
            if (step.arguments() == null || step.arguments().length() > 4000) throw new IllegalArgumentException("Step arguments too long");
            if (step.rationale() == null || step.rationale().isBlank() || step.rationale().length() > 2000)
                throw new IllegalArgumentException("Each step needs a rationale");
            if (step.scenario() != null && (step.scenario().isBlank() || step.scenario().length() > 160))
                throw new IllegalArgumentException("Scenario label must be 1..160 chars");
            Risk tier = policy.tierOf(step.tool());
            if (tier == Risk.FORBIDDEN) throw new IllegalArgumentException("Forbidden tool rejected: " + step.tool());
            Memory.checkText(step.arguments() + " " + step.rationale());
            tiers.add(tier);
        }
        String id = UUID.randomUUID().toString();
        store.transaction(() -> {
            var db = store.connection();
            try (var plan = db.prepareStatement("INSERT INTO action_plan(id,project,goal,state) VALUES(?,?,?,'proposed')")) {
                plan.setString(1,id); plan.setString(2,scope); plan.setString(3,goal);
                plan.executeUpdate();
            }
            try (var step = db.prepareStatement(
                    "INSERT INTO action_step(plan_id,seq,tool,arguments,rationale,risk,state,scenario,confirmed_by) VALUES(?,?,?,?,?,?,?,?,?)")) {
                for (int i = 0; i < steps.size(); i++) {
                    Risk tier = tiers.get(i);
                    String scenario = steps.get(i).scenario();
                    // AUTO steps are pre-confirmed. A CONFIRM step self-confirms only if its scenario is mastered.
                    boolean mastered = tier == Risk.CONFIRM && scenario != null && mastery(scope,scenario).autonomous();
                    String state = tier == Risk.AUTO || mastered ? "confirmed" : "proposed";
                    String confirmedBy = tier == Risk.AUTO ? "auto" : mastered ? "mastery" : null;
                    step.setString(1,id); step.setInt(2,i);
                    step.setString(3,steps.get(i).tool()); step.setString(4,steps.get(i).arguments());
                    step.setString(5,steps.get(i).rationale()); step.setString(6,tier.name());
                    step.setString(7,state); step.setString(8,scenario); step.setString(9,confirmedBy);
                    step.addBatch();
                }
                step.executeBatch();
            }
        });
        return plan(id);
    }

    /** Attach a ledger so decisions are recorded to Markdown and committed. Optional; best-effort. */
    public ActionLoop withLedger(Ledger ledger) { this.ledger = ledger; return this; }

    /**
     * 接上内核风险门：每一步执行前先过门。
     *
     * <p>三种判定各自的意思（判定本身仍然只发生在 {@link Gate#decide} 里，这里只照办）：
     * <ul>
     *   <li>{@code DENY}：永久禁止或命中硬红线。这一步**永远不执行**，无论本循环的 policy 说 AUTO
     *       还是 CONFIRM、无论掌握度攒了多少——掌握度排在硬红线之后，这里也不会替它开例外。</li>
     *   <li>{@code ASK}：内核要求人工点头。只有本计划里确实有**人**确认过这一步
     *       （{@code confirmed_by=human}，即 {@link #confirm} 走过）才算数；
     *       掌握度自放行与 AUTO 预确认都不算——那是本循环自己的判断，不能替内核那一次点头。</li>
     *   <li>{@code RUN}：放行，本循环照自己的状态机执行。</li>
     * </ul>
     *
     * <p>为什么 ASK 要按 {@code confirmed_by} 判：这条路上「人工确认」已经是一次可追溯的落库动作
     * （{@code action_step.confirmed_by}），它就是内核要的那一次点头；而掌握度是「同类调用攒够了次数」，
     * 性质不同，内核的门没有认过它。
     *
     * @param specs 内核的工具表；传 null 时风险档退回本循环 policy 声明的那一档。
     *              工具表能给出更权威的档位（同一个工具名在本体里怎么声明就怎么判），
     *              但两种来源都不会漏掉硬红线——红线与工具名/参数一起匹配，与档位无关。
     */
    public ActionLoop withGate(Gate gate, ToolRegistry specs) {
        if (gate == null) { this.guard = null; return this; }
        this.guard = step -> {
            var decision = gate.decide(specOf(step, specs), step.arguments());
            return switch (decision.verdict()) {
                case DENY -> decision.reason();
                case ASK -> "human".equals(step.confirmedBy())
                    ? null
                    : decision.reason() + "（未经人工确认，这一步不执行）";
                case RUN -> null;
            };
        };
        return this;
    }

    /** 同上，风险档取本循环 policy 声明的那一档（调用方手里没有内核工具表时用它）。 */
    public ActionLoop withGate(Gate gate) { return withGate(gate, null); }

    /**
     * 接上**单向**的内核否决端口（{@link Guard}）：插件自己驱动执行时用这一档。
     *
     * <p>它与 {@link #withGate} 的差别只是信息量：端口只带得动「否决/不否决」这一位，
     * 所以 ASK 这一档不会在这里变成否决——插件自己的确认状态机（confirm、掌握度、界面上的
     * 「确认发送」）就是它那一次点头，内核在这里保留的权力是「不许」。
     * 传 null 或 {@link Guard#NONE} 等于没有门。
     */
    public ActionLoop withGuard(Guard host) {
        this.guard = host == null ? null : step -> host.refuse(step.tool(), step.arguments());
        return this;
    }

    /**
     * 交给风险门的那张「工具声明」。
     *
     * <p>硬红线先跑，与这张声明的档位无关，所以工具表里查不到这个工具时按本循环的 policy 档位造一张
     * 也不会漏掉底线；风险档只影响 ASK/AUTO 那条分支。
     */
    private static ToolSpec specOf(Step step, ToolRegistry specs) {
        var declared = specs == null ? null : specs.find(step.tool()).orElse(null);
        if (declared != null) return declared;
        return ToolSpec.of(step.tool()).risk(tierOf(step.risk())).handler(ignored -> "").build();
    }

    private static ToolSpec.Risk tierOf(Risk risk) {
        return switch (risk) {
            case AUTO -> ToolSpec.Risk.AUTO;
            case CONFIRM -> ToolSpec.Risk.CONFIRM;
            case FORBIDDEN -> ToolSpec.Risk.FORBIDDEN;
        };
    }

    /** Confirm one CONFIRM-tier step, authorising its execution. Marked as a human confirmation. */
    public Step confirm(String planId, int seq) throws SQLException {
        String id = UUID.fromString(planId).toString();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE action_step SET state='confirmed',confirmed_by='human' WHERE plan_id=? AND seq=? AND state='proposed'")) {
                sql.setString(1,id); sql.setInt(2,seq);
                if (sql.executeUpdate() != 1) throw new IllegalStateException("Only a proposed step can be confirmed");
            }
        }
        Step step = step(planId,seq);
        log("confirm", step, "human", "step " + seq + " of plan " + id, "confirmed");
        return step;
    }

    /** Reject one proposed step: it will not run, and its scenario's mastery is reset (a correction). */
    public Step reject(String planId, int seq) throws SQLException {
        String id = UUID.fromString(planId).toString();
        Step target = step(planId,seq);
        if (!target.state().equals("proposed")) throw new IllegalStateException("Only a proposed step can be rejected");
        String project = plan(id).project();
        try {
            store.transaction(() -> {
                try (var sql = store.connection().prepareStatement("UPDATE action_step SET state='skipped' WHERE plan_id=? AND seq=? AND state='proposed'")) {
                    sql.setString(1,id); sql.setInt(2,seq);
                    if (sql.executeUpdate() != 1) throw new IllegalStateException("Only a proposed step can be rejected");
                }
                if (target.scenario() != null) correction(project, target.scenario());
            });
        } catch (SQLException | RuntimeException failure) {
            throw failure;
        } catch (Exception other) {
            throw new SQLException(other.getMessage(), other);
        }
        log("reject", target, "human", "step " + seq + " of plan " + id, "skipped; mastery reset");
        return step(planId,seq);
    }

    /** Skip one step without a mastery penalty (no longer relevant, not a correction). */
    public Step skip(String planId, int seq) throws SQLException {
        String id = UUID.fromString(planId).toString();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE action_step SET state='skipped' WHERE plan_id=? AND seq=? AND state='proposed'")) {
                sql.setString(1,id); sql.setInt(2,seq);
                if (sql.executeUpdate() != 1) throw new IllegalStateException("Only a proposed step can be skipped");
            }
        }
        return step(planId,seq);
    }

    /**
     * Run confirmed steps in order. Stops at the first step still awaiting confirmation (plan stays
     * runnable), skips already-executed steps on a re-run, and halts the plan as failed if a step throws.
     */
    public Plan run(String planId) throws Exception {
        String id = UUID.fromString(planId).toString();
        Plan plan = plan(id);
        if (plan.state().equals("done") || plan.state().equals("failed")) return plan;
        for (Step step : steps(id)) {
            switch (step.state()) {
                case "executed", "skipped" -> { continue; }
                case "proposed" -> { markPlan(id,"blocked"); return plan(id); } // waits for human confirmation
                case "confirmed" -> runStep(id,plan.project(),step);
                default -> throw new IllegalStateException("Unexpected step state: " + step.state());
            }
        }
        markPlan(id,"done");
        var completed = steps(id);
        if (completed.stream().allMatch(step -> step.state().equals("executed"))) {
            try {
                if (autoCapture) {
                    for (Step step : completed) {
                        if (step.risk() == Risk.CONFIRM && step.scenario() != null) {
                            var m = mastery(plan.project(), step.scenario());
                            if (m.autonomous() && !procedureExists(plan.project(), "auto:" + step.scenario()))
                                captureProcedure(id, "auto:" + step.scenario());
                        }
                    }
                }
                if (reflector != null && completed.size() >= 2) reflect(id);
            } catch (Exception failure) {
                System.getLogger(ActionLoop.class.getName()).log(System.Logger.Level.WARNING,
                    "Plan completed but workflow learning failed for " + id, failure);
            }
        }
        return plan(id);
    }

    private void runStep(String planId, String scope, Step step) throws Exception {
        // 先过内核风险门，再动手。位置在工具调用之前、且在 try 之外：
        // 否决不是工具失败，所以不走下面那条「失败即撤销掌握度」的分支（人是按策略被挡的，
        // 不是它做错了什么，把掌握度清零等于把一次合规的批准也罚掉）。
        String vetoed = guard == null ? null : guard.refuse(step);
        if (vetoed != null) refuse(planId, step, vetoed);
        String result;
        try {
            result = tools.get(step.tool()).run(step.arguments());
        } catch (Exception failure) {
            // Execution failure resets the scenario's mastery (autonomy is revoked on a mistake).
            try {
                store.transaction(() -> {
                    markPlan(planId,"failed");
                    try (var sql = store.connection().prepareStatement("UPDATE action_step SET state='failed',result=? WHERE plan_id=? AND seq=?")) {
                        sql.setString(1,failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()));
                        sql.setString(2,planId); sql.setInt(3,step.seq());
                        sql.executeUpdate();
                    }
                    if (step.scenario() != null) correction(scope,step.scenario());
                });
            } catch (SQLException | RuntimeException rollbackFailure) {
                throw rollbackFailure;
            } catch (Exception other) {
                throw new SQLException(other.getMessage(), other);
            }
            log("fail", step, step.confirmedBy(), step.tool() + "(" + step.arguments() + ")",
                failure.getClass().getSimpleName() + (step.scenario() == null ? "" : "; mastery reset"));
            throw failure;
        }
        if (result == null) result = "";
        // Persist step result and its audit record atomically so a restart never double-executes.
        String outcome = result;
        try {
            store.transaction(() -> {
                try (var sql = store.connection().prepareStatement("UPDATE action_step SET state='executed',result=? WHERE plan_id=? AND seq=?")) {
                    sql.setString(1,outcome); sql.setString(2,planId); sql.setInt(3,step.seq());
                    sql.executeUpdate();
                }
                String summary = step.tool() + "(" + step.arguments() + ") [" + step.risk() + "] → "
                    + (outcome.length() > 1200 ? outcome.substring(0,1200) + "…" : outcome);
                memory.append(scope,"action/" + planId + "/" + step.seq(),0,summary,"action-loop","executed-action");
                // A successful CONFIRM step with a scenario builds mastery toward autonomous takeover.
                if (step.risk() == Risk.CONFIRM && step.scenario() != null) approval(scope,step.scenario());
            });
        } catch (SQLException | RuntimeException failure) {
            throw failure;
        } catch (Exception other) {
            throw new SQLException(other.getMessage(), other);
        }
        log("execute", step, step.confirmedBy(), step.tool() + "(" + step.arguments() + ")",
            result.length() > 200 ? result.substring(0,200) + "…" : result);
        if (step.risk() == Risk.CONFIRM && step.scenario() != null) {
            Mastery m = mastery(scope, step.scenario());
            if (m.autonomous() && m.streak() == m.threshold()) {
                log("promote", step, "mastery", step.scenario(), "reached threshold " + m.threshold() + "; now autonomous");
            }
        }
    }

    /**
     * 内核否决了这一步：绝不执行，也不悄悄跳过。
     *
     * <p>为什么落成 {@code failed} 而不是 {@code skipped}：{@code skipped} 的意思是「不再需要做」，
     * 而这里的意思是「它想做、内核不让做」。用户要看见后者，所以原因原样写进这一步的结果；
     * 台账另记一条 {@code refuse}（决定方是 gate，不是 human，也不是 mastery）。
     *
     * <p>为什么整张计划一起判失败：这一步没做成，后面那些「在它之后才有意义」的步骤就失去了前提。
     * 判失败之后 {@link #run} 会直接返回，重跑也不会再把它捡起来——不会出现「拒绝一次、下次偷偷执行」。
     *
     * <p>然后抛出去：静默返回会让调用方以为计划跑完了（P10 不做静默降级）。
     */
    private void refuse(String planId, Step step, String reason) throws Exception {
        try {
            store.transaction(() -> {
                markPlan(planId,"failed");
                try (var sql = store.connection().prepareStatement(
                        "UPDATE action_step SET state='failed',result=? WHERE plan_id=? AND seq=?")) {
                    sql.setString(1,"内核风险门否决：" + reason);
                    sql.setString(2,planId); sql.setInt(3,step.seq());
                    sql.executeUpdate();
                }
            });
        } catch (SQLException | RuntimeException failure) {
            throw failure;
        } catch (Exception other) {
            throw new SQLException(other.getMessage(), other);
        }
        log("refuse", step, "gate", step.tool() + "(" + step.arguments() + ")", reason);
        throw new IllegalStateException("内核风险门否决了这一步：" + reason);
    }

    // Mastery bookkeeping. Callers hold the open transaction.
    private void approval(String scope, String scenario) throws SQLException {
        try (var sql = store.connection().prepareStatement("""
                MERGE INTO scenario_mastery(scope,scenario,streak,approvals,corrections,updated)
                KEY(scope,scenario)
                VALUES(?,?,
                    COALESCE((SELECT streak FROM scenario_mastery WHERE scope=? AND scenario=?),0)+1,
                    COALESCE((SELECT approvals FROM scenario_mastery WHERE scope=? AND scenario=?),0)+1,
                    COALESCE((SELECT corrections FROM scenario_mastery WHERE scope=? AND scenario=?),0),
                    CURRENT_TIMESTAMP)
                """)) {
            for (int i = 0; i < 4; i++) { sql.setString(i*2+1,scope); sql.setString(i*2+2,scenario); }
            sql.executeUpdate();
        }
    }

    private void correction(String scope, String scenario) throws SQLException {
        try (var sql = store.connection().prepareStatement("""
                MERGE INTO scenario_mastery(scope,scenario,streak,approvals,corrections,updated)
                KEY(scope,scenario)
                VALUES(?,?,0,
                    COALESCE((SELECT approvals FROM scenario_mastery WHERE scope=? AND scenario=?),0),
                    COALESCE((SELECT corrections FROM scenario_mastery WHERE scope=? AND scenario=?),0)+1,
                    CURRENT_TIMESTAMP)
                """)) {
            for (int i = 0; i < 3; i++) { sql.setString(i*2+1,scope); sql.setString(i*2+2,scenario); }
            sql.executeUpdate();
        }
    }

    /** Current mastery of a scenario within a project. */
    public Mastery mastery(Path project, String scenario) throws Exception {
        return mastery(memory.projectScope(project.toRealPath().toString()), scenario);
    }

    private Mastery mastery(String scope, String scenario) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT streak,approvals,corrections FROM scenario_mastery WHERE scope=? AND scenario=?")) {
                sql.setString(1,scope); sql.setString(2,scenario);
                try (var rows = sql.executeQuery()) {
                    if (!rows.next()) return new Mastery(scenario,0,0,0,threshold,false);
                    int streak = rows.getInt(1);
                    return new Mastery(scenario,streak,rows.getInt(2),rows.getInt(3),threshold,streak >= threshold);
                }
            }
        }
    }

    // Best-effort ledger write; a ledger failure must never break or roll back a persisted action.
    private void log(String event, Step step, String decidedBy, String detail, String outcome) {
        if (ledger == null) return;
        try {
            ledger.record(new Ledger.Entry(event, step.scenario(), step.risk().name(), decidedBy, detail, outcome));
        } catch (Exception ignored) {
            System.getLogger(ActionLoop.class.getName()).log(System.Logger.Level.WARNING, "Ledger write failed for " + event);
        }
    }

    private void markPlan(String id, String state) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE action_plan SET state=? WHERE id=?")) {
                sql.setString(1,state); sql.setString(2,id);
                sql.executeUpdate();
            }
        }
    }

    public Plan plan(String planId) throws SQLException {
        String id = UUID.fromString(planId).toString();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT project,goal,state FROM action_plan WHERE id=?")) {
                sql.setString(1,id);
                try (var rows = sql.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("Unknown plan");
                    return new Plan(id,rows.getString(1),rows.getString(2),rows.getString(3));
                }
            }
        }
    }

    public List<Step> steps(String planId) throws SQLException {
        String id = UUID.fromString(planId).toString();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT seq,tool,arguments,rationale,risk,state,result,scenario,confirmed_by FROM action_step WHERE plan_id=? ORDER BY seq")) {
                sql.setString(1,id);
                var list = new ArrayList<Step>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) list.add(new Step(rows.getInt(1),rows.getString(2),rows.getString(3),
                        rows.getString(4),Risk.valueOf(rows.getString(5)),rows.getString(6),rows.getString(7),
                        rows.getString(8),rows.getString(9)));
                }
                return list;
            }
        }
    }

    public Step step(String planId, int seq) throws SQLException {
        return steps(planId).stream().filter(s -> s.seq() == seq).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown step"));
    }

    // ---- Learned procedures: capture a model-produced plan once, replay it deterministically ----

    /**
     * Capture the executed steps of a finished plan as a reusable, model-free procedure. Argument
     * substrings may be templated by the caller as {@code {{key}}} placeholders before capture so
     * that replay can fill in fresh values. Re-capturing the same name overwrites the procedure.
     */
    public void captureProcedure(String planId, String name) throws Exception {
        if (name == null || name.isBlank() || name.length() > 160) throw new IllegalArgumentException("Procedure name must be 1..160 chars");
        String id = UUID.fromString(planId).toString();
        if (!plan(id).state().equals("done")) throw new IllegalStateException("Finish plan before capture");
        String scope = plan(id).project();
        var executed = steps(id).stream().filter(s -> s.state().equals("executed")).toList();
        if (executed.isEmpty()) throw new IllegalStateException("No executed steps to capture");
        store.transaction(() -> {
            var db = store.connection();
            try (var del = db.prepareStatement("DELETE FROM procedure_step WHERE scope=? AND name=?")) {
                del.setString(1,scope); del.setString(2,name); del.executeUpdate();
            }
            try (var ins = db.prepareStatement(
                    "INSERT INTO procedure_step(scope,name,seq,tool,arguments,rationale,scenario) VALUES(?,?,?,?,?,?,?)")) {
                int seq = 0;
                for (Step s : executed) {
                    ins.setString(1,scope); ins.setString(2,name); ins.setInt(3,seq++);
                    ins.setString(4,s.tool()); ins.setString(5,s.arguments()); ins.setString(6,s.rationale());
                    ins.setString(7,s.scenario());
                    ins.addBatch();
                }
                ins.executeBatch();
            }
        });
    }

    /** Review a complete trace. Store the model's guidance as a candidate, separate from tool permissions. */
    public String reflect(String planId) throws Exception {
        var plan = plan(planId);
        String subject = "workflow-review/" + plan.id();
        var prior = memory.latest(plan.project(), subject);
        if (prior.isPresent()) return prior.get().body();
        var trace = steps(plan.id());
        if (!plan.state().equals("done") || trace.size() < 2 || trace.stream().anyMatch(s -> !s.state().equals("executed")))
            throw new IllegalStateException("Reflection requires a completed multi-step plan");
        if (reflector == null) throw new IllegalStateException("Configure a reflection model");
        var evidence = new StringBuilder(plan.goal());
        for (Step step : trace) {
            evidence.append("\n").append(step.seq()).append(" ").append(step.tool()).append(" ")
                .append(step.rationale()).append(" => ").append(step.result(), 0, Math.min(step.result().length(), 600));
        }
        Memory.checkText(evidence.toString());
        String review = reflector.review(evidence.toString(),
            "根据执行证据总结适用条件、可变输入、操作顺序、成功判据、失败处理和待复验项。区分工具返回成功与目标已验收。省略账号、消息正文和具体路径。");
        memory.append(plan.project(), subject, 0, review, "plan:" + plan.id(), "workflow-candidate");
        return review;
    }

    /** Create a fresh gated plan from a reviewed trace; every argument must be bound for this run. */
    public Plan reuseReviewed(Path project, String sourceId, String goal, List<String> arguments) throws Exception {
        var source = plan(sourceId);
        if (!source.project().equals(memory.projectScope(project.toRealPath().toString()))
            || memory.latest(source.project(), "workflow-review/" + source.id()).isEmpty())
            throw new IllegalArgumentException("No reviewed workflow in this project");
        var trace = steps(source.id());
        if (arguments.size() != trace.size()) throw new IllegalArgumentException("Supply one argument per step");
        var requests = new ArrayList<StepRequest>();
        for (int i = 0; i < trace.size(); i++)
            requests.add(new StepRequest(trace.get(i).tool(), arguments.get(i), trace.get(i).rationale()));
        return propose(project, goal, requests);
    }

    /** Turn automatic capture of mastered scenarios on or off (default on). */
    public ActionLoop withAutoCapture(boolean enabled) { this.autoCapture = enabled; return this; }

    /** Names of the reusable workflows captured for this project (manual and {@code auto:} ones). */
    public List<String> procedures(Path project) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT DISTINCT name FROM procedure_step WHERE scope=? ORDER BY name")) {
                sql.setString(1, scope);
                var out = new ArrayList<String>();
                try (var rows = sql.executeQuery()) { while (rows.next()) out.add(rows.getString(1)); }
                return out;
            }
        }
    }

    public boolean hasProcedure(Path project, String name) throws Exception {
        return procedureExists(memory.projectScope(project.toRealPath().toString()), name);
    }

    /** One captured step, as stored — the portable unit a {@link WorkflowSpec} carries. */
    public record ProcedureStep(String tool, String arguments, String rationale, String scenario) {}

    /** Read a captured procedure's steps, so it can be exported to a portable, inspectable spec. */
    public List<ProcedureStep> procedureSteps(Path project, String name) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        var out = new ArrayList<ProcedureStep>();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT tool,arguments,rationale,scenario FROM procedure_step WHERE scope=? AND name=? ORDER BY seq")) {
                sql.setString(1,scope); sql.setString(2,name);
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) out.add(new ProcedureStep(rows.getString(1),rows.getString(2),rows.getString(3),rows.getString(4)));
                }
            }
        }
        return out;
    }

    /**
     * Install a workflow's steps as a replayable procedure — the import side of pluggable workflows.
     * A human-authored spec file and an agent-captured procedure land in the exact same table, so both
     * are replayed and gated identically. Replaces any existing procedure of the same name.
     */
    public void importProcedure(Path project, String name, List<ProcedureStep> steps) throws Exception {
        if (name == null || name.isBlank() || name.length() > 160) throw new IllegalArgumentException("Procedure name must be 1..160 chars");
        if (steps == null || steps.isEmpty()) throw new IllegalArgumentException("A workflow needs at least one step");
        String scope = memory.projectScope(project.toRealPath().toString());
        store.transaction(() -> {
            var db = store.connection();
            try (var del = db.prepareStatement("DELETE FROM procedure_step WHERE scope=? AND name=?")) {
                del.setString(1,scope); del.setString(2,name); del.executeUpdate();
            }
            try (var ins = db.prepareStatement(
                    "INSERT INTO procedure_step(scope,name,seq,tool,arguments,rationale,scenario) VALUES(?,?,?,?,?,?,?)")) {
                int seq = 0;
                for (ProcedureStep s : steps) {
                    if (s.tool() == null || s.tool().isBlank()) throw new IllegalArgumentException("Each step needs a tool");
                    ins.setString(1,scope); ins.setString(2,name); ins.setInt(3,seq++);
                    ins.setString(4,s.tool()); ins.setString(5,s.arguments()==null?"":s.arguments());
                    ins.setString(6,s.rationale()==null?"":s.rationale()); ins.setString(7,s.scenario());
                    ins.addBatch();
                }
                ins.executeBatch();
            }
        });
    }

    private boolean procedureExists(String scope, String name) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT 1 FROM procedure_step WHERE scope=? AND name=? LIMIT 1")) {
                sql.setString(1,scope); sql.setString(2,name);
                try (var rows = sql.executeQuery()) { return rows.next(); }
            }
        }
    }

    /**
     * Replay a captured procedure as a fresh plan, with {@code {{key}}} placeholders in arguments
     * replaced from {@code params}. This proposes the plan deterministically — no model is consulted.
     * Mastery and risk gating still apply: a mastered scenario's CONFIRM steps self-confirm, others
     * wait for your confirmation exactly as a model-produced plan would.
     */
    public Plan replay(Path project, String name, String goal, Map<String,String> params) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        var requests = new ArrayList<StepRequest>();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT tool,arguments,rationale,scenario FROM procedure_step WHERE scope=? AND name=? ORDER BY seq")) {
                sql.setString(1,scope); sql.setString(2,name);
                try (var rows = sql.executeQuery()) {
                    while (rows.next())
                        requests.add(new StepRequest(rows.getString(1),fill(rows.getString(2),params),rows.getString(3),rows.getString(4)));
                }
            }
        }
        if (requests.isEmpty()) throw new IllegalArgumentException("Unknown procedure: " + name);
        return propose(project, goal, requests);
    }

    private static String fill(String template, Map<String,String> params) {
        if (params == null || params.isEmpty()) return template;
        String out = template;
        for (var entry : params.entrySet()) out = out.replace("{{" + entry.getKey() + "}}", entry.getValue());
        return out;
    }

    public void close() throws SQLException {
        // 共享 owner 归它的创建者关；自己开的才关。
        if (ownsStore) store.close();
    }
}
