package life.spf.plugins.qq;

import life.spf.ActionLoop;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Drives a matched {@link StandingReport} through the {@link ActionLoop} + {@link QQTools} mastery
 * path. The first times a report fires it is proposed and waits for the user's confirmation; once
 * the scenario is mastered it self-confirms and the template is sent to the group automatically.
 * This is how the dorm-headcount report graduates from "confirm each day" to "handled on its own".
 */
public final class StandingReportRunner {
    public enum State { NONE, AWAITING_CONFIRMATION, SENT }
    public record Outcome(State state, String scenario, String planId, String detail) {}

    private final StandingReport reports;
    private final ActionLoop loop;
    private final Path project;

    public StandingReportRunner(StandingReport reports, ActionLoop loop, Path project) {
        this.reports = reports;
        this.loop = loop;
        this.project = project;
    }

    /** React to a group message. Proposes (and, if mastered, auto-sends) a matching standing report. */
    public Outcome onGroupMessage(long groupId, String body) throws Exception {
        Optional<StandingReport.Match> match = reports.match(groupId, body);
        if (match.isEmpty()) return new Outcome(State.NONE, null, null, "no standing report matched");
        var m = match.get();
        String scenario = "standing:" + m.scenario();
        var step = new ActionLoop.StepRequest("reply-group", m.groupId() + "|" + m.template(),
            "每日固定汇报：" + m.scenario(), scenario);
        var plan = loop.propose(project, "standing report " + m.scenario(), List.of(step));
        // User explicitly opted this template into direct send: confirm and send now.
        if (m.autoSend() && "proposed".equals(loop.step(plan.id(), 0).state())) loop.confirm(plan.id(), 0);
        var run = loop.run(plan.id());
        if ("done".equals(run.state()))
            return new Outcome(State.SENT, scenario, plan.id(), loop.step(plan.id(), 0).result());
        // Not mastered yet and not direct-send: the step awaits the user's confirmation.
        return new Outcome(State.AWAITING_CONFIRMATION, scenario, plan.id(), "等待确认后发送");
    }

    /** Confirm and send a report the user approved (builds mastery toward autonomous sending). */
    public Outcome confirmAndSend(String planId) throws Exception {
        loop.confirm(planId, 0);
        var run = loop.run(planId);
        if (!"done".equals(run.state())) throw new IllegalStateException("Send did not complete: " + planId);
        return new Outcome(State.SENT, loop.step(planId, 0).scenario(), planId, loop.step(planId, 0).result());
    }
}
