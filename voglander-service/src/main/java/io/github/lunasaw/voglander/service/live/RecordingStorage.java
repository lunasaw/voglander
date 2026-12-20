package io.github.lunasaw.voglander.service.live;

import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager.Segment;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager.Outcome;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager.Policy;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager.Run;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.service.live.RecordingArchiveFiles.Source;
import java.io.IOException;
import java.time.Clock;
import lombok.AllArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

@Service
@AllArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-archives.enabled", "voglander.recording-storage.enabled"}, havingValue = "true")
public class RecordingStorage {
    private static final int READ_LIMIT = 500;
    private static final int CLEAN_LIMIT = 32;

    private final RecordingStorageManager policies;
    private final RecordingArchiveManager archives;
    private final RecordingPlanManager plans;
    private final UserManager users;
    private final RecordingArchiveFiles files;
    private final RecordingArchiveMount mount;
    private final RecordingStorageVolume volume;
    private final boolean automatic;
    private final Clock clock;

    @Autowired
    RecordingStorage(RecordingStorageManager policies, RecordingArchiveManager archives, RecordingPlanManager plans,
                     UserManager users, RecordingArchiveFiles files, RecordingArchiveMount mount, RecordingStorageVolume volume,
                     @Value("${voglander.recording-storage.automatic:false}") boolean automatic,
                     @Value("${voglander.task.runtime-enabled:false}") boolean runtime,
                     @Value("${voglander.task.enabled:true}") boolean tasks) {
        this(policies, archives, plans, users, files, mount, volume, automatic && runtime && tasks, Clock.systemUTC());
    }

    public record Capacity(String nodeId, long totalBytes, long usableBytes, long indexedBytes, boolean complete) {}
    public record Retention(String nodeId, long revision, int retentionDays, boolean enabled, boolean automatic) {}
    public record Preview(String nodeId, long revision, long eligibleCount, long eligibleBytes, long excludedCount,
                          boolean complete) {}
    public record Cleanup(String nodeId, long revision, String state, long deletedCount, long deletedBytes, long failedCount) {}

    long now() { return clock.millis(); }

    public void authorize() {
        if (!users.hasEnabledUserGrant(1L, "Media:Node:List") || !users.hasEnabledUserGrant(1L, "Device:Cmd:Live")) {
            throw new SecurityException();
        }
    }

    public Capacity capacity(String node) throws IOException {
        Source source = files.source(node);
        var space = volume.space(source.root());
        var stats = scan(source, null);
        return new Capacity(node, space.total(), space.usable(), stats.bytes, stats.complete);
    }

    public Retention policy(String node) throws IOException {
        return retention(node, policies.get(binding(files.source(node))));
    }

    public Retention save(String node, long revision, int days, boolean enabled) throws IOException {
        String binding = binding(files.source(node));
        authorize();
        return retention(node, policies.save(binding, node, revision, days, enabled));
    }

    private Retention retention(String node, Policy policy) {
        return policy == null ? new Retention(node, 0, 0, false, false)
            : new Retention(node, policy.revision(), policy.days(), policy.enabled(), automatic && policy.enabled());
    }

    public Preview preview(String node) throws IOException {
        Source source = files.source(node);
        Policy policy = policies.get(binding(source));
        var stats = scan(source, policy == null ? new Policy(binding(source), node, 0, 0, false, 0, "") : policy);
        var current = policies.get(binding(source));
        if (policy == null ? current != null : current == null || current.revision() != policy.revision()) {
            throw new IOException("Retention changed during preview");
        }
        return new Preview(node, policy == null ? 0 : policy.revision(), stats.count, stats.bytes, stats.excluded, stats.complete);
    }

    public Cleanup cleanup(String node) throws IOException {
        var last = policies.result(binding(files.source(node)), now());
        return new Cleanup(node, last.revision(), last.state(), last.deleted(), last.bytes(), last.failed());
    }

    private static class Stats {
        long count;
        long bytes;
        long excluded;
        boolean complete = true;
    }

    /** Snapshot of indexed rows, never a directory walk. Only preview needs proof of file contents. */
    private Stats scan(Source source, Policy preview) throws IOException {
        var stats = new Stats();
        String after = "";
        for (int page = 0; page < 4; page++) {
            var rows = archives.page(source.node(), after, READ_LIMIT);
            for (Segment row : rows) {
                after = row.key();
                if ("DELETED".equals(row.state()) || "MISSING".equals(row.state())) continue;
                if (!"ACTIVE".equals(row.state()) || !files.belongs(source, row) || row.bytes() <= 0) {
                    stats.complete = false;
                    stats.excluded++;
                    continue;
                }
                if (preview != null) {
                    if (!eligible(preview, row, "ACTIVE")) {
                        stats.excluded++;
                        continue;
                    }
                    try {
                        files.verify(row);
                    } catch (IOException changed) {
                        stats.complete = false;
                        stats.excluded++;
                        continue;
                    }
                }
                stats.count++;
                stats.bytes = Math.addExact(stats.bytes, row.bytes());
            }
            if (rows.size() < READ_LIMIT) break;
            if (page == 3) stats.complete = false;
        }
        sameMount(source);
        return stats;
    }

    private boolean eligible(Policy policy, Segment row, String state) {
        long time = now();
        return policy.enabled() && policy.days() >= 1 && policy.days() <= 3650 && policy.node().equals(row.nodeId())
            && state.equals(row.state()) && "record-plan".equals(row.app()) && row.startedAt() > 0
            && row.closedAt() > row.startedAt() && row.closedAt() < time - policy.days() * 86_400_000L
            && row.bytes() > 0 && row.protectedUntil() <= time && !archives.hasReaders(row.key())
            && plans.containsClosedRun(row.nodeId(), row.nodePk(), row.deviceId(), row.channelId(), row.stream(),
                row.startedAt(), row.closedAt());
    }

    private static String binding(Source source) {
        return RecordingArchiveFiles.hash(source.node() + "\n" + source.pk() + "\n"
            + source.mountIdentity() + "\n" + source.zone().getId());
    }

    private void sameMount(Source source) throws IOException {
        if (!source.equals(files.source(source.node()))) throw new IOException("Archive mount changed");
    }

    void execute(String binding, long revision, long slot, Runnable checkpoint) {
        Assert.state(automatic, "Storage cleanup disabled");
        checkpoint.run();
        Run run = policies.claim(binding, revision, slot, now());
        if (run == null) return;
        String cursor = run.policy().after();
        boolean failed = false;
        try {
            authorize();
            Source source = files.source(run.policy().node());
            Assert.state(binding.equals(binding(source)), "Storage generation changed");
            var rows = archives.page(source.node(), cursor, CLEAN_LIMIT);
            for (Segment row : rows) {
                checkpoint.run();
                cursor = row.key();
                if ("DELETING".equals(row.state())) failed = true;
                if (!eligible(run.policy(), row, "ACTIVE")) continue;
                if (!files.belongs(source, row)) throw new IOException("Archive ownership unknown");
                files.verify(row);
                if (policies.pin(run, row.key(), now())) {
                    remove(run, row, source, checkpoint);
                }
            }
            if (rows.size() < CLEAN_LIMIT) cursor = "";
        } catch (IOException | RuntimeException unavailable) {
            policies.finish(run, cursor, true);
            throw new IllegalStateException("录像清理未完成");
        }
        policies.finish(run, cursor, failed);
        if (failed) throw new IllegalStateException("录像清理存在待复核记录");
    }

    private void remove(Run run, Segment row, Source source, Runnable checkpoint) throws IOException {
        Outcome outcome = Outcome.UNTOUCHED;
        try {
            var path = files.verify(row);
            try (var isolation = volume.prepare(source.root(), path, row.key())) {
                recheck(run, row, source, checkpoint);
                outcome = Outcome.UNCERTAIN;
                var quarantined = isolation.move();
                var meta = mount.inspect(quarantined);
                if (meta.bytes() != row.bytes() || !row.fingerprint().equals(meta.fingerprint())
                    || meta.durationMs() != row.closedAt() - row.startedAt()) {
                    throw new IOException("Archive changed in quarantine");
                }
                recheck(run, row, source, checkpoint);
                isolation.delete();
                outcome = Outcome.DELETED;
            }
        } finally {
            policies.release(run, row, outcome);
        }
    }

    private void recheck(Run run, Segment row, Source source, Runnable checkpoint) throws IOException {
        checkpoint.run();
        authorize();
        sameMount(source);
        var claimed = archives.find(row.key());
        if (claimed == null || !row.key().equals(claimed.key()) || !files.belongs(source, claimed)
            || claimed.startedAt() != row.startedAt() || claimed.closedAt() != row.closedAt() || claimed.bytes() != row.bytes()
            || !eligible(run.policy(), claimed, "DELETING") || !policies.owns(run, row.key(), now())) {
            throw new IOException("Archive protection changed");
        }
    }
}
