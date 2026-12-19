package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.repository.entity.RecordingPlanDO;
import io.github.lunasaw.voglander.repository.entity.RecordingRunDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingPlanMapper;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Edits and run ownership have separate versions. Only the claimed generation may advance a run. */
@Component
@RequiredArgsConstructor
public class RecordingPlanManager {
    public record Source(String protocol, String deviceId, String channelId) {
        public boolean onvif() { return "ONVIF".equals(protocol); }
    }
    public record Window(String zoneId, List<Integer> days, String start, String end, boolean enabled) {}
    public record Plan(long id, long revision, Source source, Window window, String state, String runId, long nextDue) {}
    public record Run(String id, long planId, String liveId, String acquisition, String node, Long nodePk, String stream, boolean proxyOwned) {}
    public record Claim(Plan plan, String token) {}
    public static class Conflict extends RuntimeException {}

    private static final long LEASE_MS = 120_000L;
    private final RecordingPlanMapper mapper;

    public Plan get(long id) {
        return plan(mapper.selectById(id));
    }

    public List<Plan> page(long after, int limit, boolean onvif) {
        return mapper.page(after, limit, onvif ? 1 : 0).stream().map(this::plan).toList();
    }

    public boolean assigned(Source source) {
        return mapper.findSource(source.protocol(), source.deviceId(), source.channelId()) != null;
    }

    @Transactional
    public Plan create(Source source, Window window) {
        var row = settings(window);
        row.setProtocol(source.protocol());
        row.setDeviceId(source.deviceId());
        row.setChannelId(source.channelId());
        require(mapper.insert(row));
        return get(row.getId());
    }

    @Transactional
    public Plan revise(long id, long revision, Window window) {
        var row = settings(window);
        row.setId(id);
        row.setRevision(revision);
        if (mapper.revise(row) != 1) throw new Conflict();
        return get(id);
    }

    private RecordingPlanDO settings(Window window) {
        var row = new RecordingPlanDO();
        row.setZoneId(window.zoneId());
        row.setWeekdays(window.days().stream().map(String::valueOf).collect(Collectors.joining(",")));
        row.setStartAt(window.start());
        row.setEndAt(window.end());
        row.setEnabled(window.enabled() ? 1 : 0);
        return row;
    }

    private Plan plan(RecordingPlanDO row) {
        if (row == null) return null;
        var source = new Source(row.getProtocol(), row.getDeviceId(), row.getChannelId());
        List<Integer> days = Arrays.stream(row.getWeekdays().split(",")).map(Integer::valueOf).toList();
        var window = new Window(row.getZoneId(), days, row.getStartAt(), row.getEndAt(), row.getEnabled() == 1);
        return new Plan(row.getId(), row.getRevision(), source, window, row.getRunState(), row.getRunId(), row.getNextDue());
    }

    public List<Plan> due(long now) {
        return mapper.due(now).stream().map(this::plan).toList();
    }

    public boolean advance(Plan plan, long next) {
        return mapper.advance(plan.id(), plan.revision(), plan.nextDue(), next) == 1;
    }

    @Transactional
    public Claim claim(long planId, long revision, long now) {
        String token = generation();
        if (mapper.claim(planId, revision, token, now, now + LEASE_MS) == 0) return null;
        return new Claim(get(planId), token);
    }

    public Run run(String id) {
        var row = Objects.requireNonNull(mapper.run(id));
        if (row.getClosedAt() != null) throw new IllegalStateException("录像代次已关闭");
        return new Run(id, row.getPlanId(), row.getLiveId(), row.getAcquisition(), row.getNodeId(), row.getNodePk(), row.getStreamName(), Integer.valueOf(1).equals(row.getProxyOwned()));
    }

    @Transactional
    public String begin(Claim claim, long now) {
        var run = new RecordingRunDO();
        run.setRunId(generation());
        run.setPlanId(claim.plan().id());
        run.setStartedAt(now);
        mark(claim, run.getRunId(), "STARTING", now, false);
        require(mapper.start(run));
        return run.getRunId();
    }

    @Transactional
    public void bind(Claim claim, Run run, long now) {
        mark(claim, run.id(), "STARTING", now, false);
        require(mapper.bind(run.id(), run.liveId(), run.acquisition(), run.node(), run.nodePk(), run.stream()));
    }

    @Transactional
    public void ownProxy(Claim claim, String run, long now) {
        mark(claim, run, "STARTING", now, false);
        require(mapper.ownProxy(run));
    }

    public void mark(Claim claim, String run, String state, long now, boolean release) {
        require(mapper.transition(claim.plan().id(), claim.token(), run, state, release ? null : claim.token(),
            now, release ? 0L : now + LEASE_MS));
    }

    @Transactional
    public void end(Claim claim, String run, long now, boolean failed) {
        mark(claim, null, failed ? "FAILED" : "STOPPED", now, true);
        if (run != null) require(mapper.close(run, now));
    }

    public boolean containsClosedRun(String nodeId, long nodePk, String deviceId, String channelId, String stream,
            long startedAt, long closedAt) {
        if (stream == null || nodeId == null || nodePk <= 0 || closedAt <= startedAt) return false;
        var run = mapper.closed(nodeId, nodePk, deviceId, channelId, stream, startedAt, closedAt);
        if (run == null || !stream.equals(run.getStreamName()) || !nodeId.equals(run.getNodeId())
            || !Long.valueOf(nodePk).equals(run.getNodePk()) || !Integer.valueOf(1).equals(run.getProxyOwned())
            || run.getClosedAt() == null || run.getStartedAt() == null
            || run.getClosedAt() < closedAt || run.getStartedAt() > startedAt) return false;
        var source = get(run.getPlanId()).source();
        return source.deviceId().equals(deviceId) && source.channelId().equals(channelId);
    }

    private static String generation() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static void require(int count) {
        if (count != 1) throw new IllegalStateException("录像计划持有者已变更");
    }
}
