package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager.Segment;
import io.github.lunasaw.voglander.repository.entity.RecordingStorageDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingStorageMapper;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

/** All persisted timestamps are epoch milliseconds. File operations always occur outside these transactions. */
@Component
@RequiredArgsConstructor
public class RecordingStorageManager {
    private static final long LEASE = 900_000;
    private final RecordingStorageMapper policies;
    private final RecordingArchiveManager archives;

    public static class Conflict extends RuntimeException {}
    public record Policy(String binding, String node, long revision, int days, boolean enabled, long due, String after) {}
    public record Run(Policy policy, String token) {}
    public record Result(long revision, String state, long deleted, long bytes, long failed) {}
    public enum Outcome { DELETED, UNTOUCHED, UNCERTAIN }

    public Policy get(String binding) {
        var row = policies.get(binding);
        return row == null ? null : policy(row);
    }

    public Result result(String binding, long now) {
        var row = policies.get(binding);
        if (row == null) return new Result(0, "IDLE", 0, 0, 0);
        boolean expired = "RUNNING".equals(row.getRunState()) && row.getLeaseUntil() <= now;
        return new Result(row.getRunRevision(), expired ? "FAILED" : row.getRunState(),
            row.getDeletedCount(), row.getDeletedBytes(), row.getFailedCount() + (expired ? 1 : 0));
    }

    public Policy save(String binding, String node, long revision, int days, boolean enabled) {
        Assert.isTrue(revision >= 0 && revision < Long.MAX_VALUE && days >= 1 && days <= 3650, "Invalid retention");
        int flag = enabled ? 1 : 0;
        try {
            int count = revision == 0 ? policies.create(binding, node, days, flag)
                : policies.revise(binding, node, revision, days, flag);
            if (count != 1) throw new Conflict();
        } catch (DuplicateKeyException duplicate) {
            throw new Conflict();
        }
        return new Policy(binding, node, revision + 1, days, enabled, 0, "");
    }

    public List<Policy> due(long now) {
        return policies.due(now).stream().map(RecordingStorageManager::policy).toList();
    }

    public boolean submit(Policy policy, long now, long next) {
        return policies.submit(policy.binding(), policy.revision(), policy.due(), now, next) == 1;
    }

    @Transactional(rollbackFor = Exception.class)
    public Run claim(String binding, long revision, long slot, long now) {
        String token = UUID.randomUUID().toString().replace("-", "");
        if (policies.claim(binding, revision, slot, token, now, now + LEASE) != 1) return null;
        return new Run(get(binding), token);
    }

    /** Pin both policy revision and archive generation. No lease takeover while a file action is outstanding. */
    @Transactional(rollbackFor = Exception.class)
    public boolean pin(Run run, String key, long now) {
        var policy = run.policy();
        require(policies.pin(policy.binding(), policy.revision(), run.token(), key, now, now + LEASE) == 1);
        if (archives.claimDeletion(key, now)) return true;
        require(policies.release(policy.binding(), run.token(), key, 0, 0) == 1);
        return false;
    }

    public boolean owns(Run run, String key, long now) {
        var row = policies.get(run.policy().binding());
        return row != null && run.token().equals(row.getOwnerToken()) && key.equals(row.getPendingKey())
            && row.getLeaseUntil() > now && row.getRevision() == run.policy().revision()
            && row.getEnabled() == 1 && row.getRetentionDays() == run.policy().days();
    }

    /** An unknown move or unlink result must NEVER reactivate the original key. */
    @Transactional(rollbackFor = Exception.class)
    public void release(Run run, Segment row, Outcome outcome) {
        boolean deleted = outcome == Outcome.DELETED;
        require(policies.release(run.policy().binding(), run.token(), row.key(),
            deleted ? 1 : 0, deleted ? row.bytes() : 0) == 1);
        if (outcome != Outcome.UNCERTAIN) require(archives.finishDeletion(row.key(), deleted));
    }

    public void finish(Run run, String cursor, boolean failed) {
        require(policies.finish(run.policy().binding(), run.token(), cursor, failed ? 1 : 0) == 1);
    }

    private static void require(boolean changed) {
        Assert.state(changed, "Storage cleanup claim unavailable");
    }

    private static Policy policy(RecordingStorageDO row) {
        return new Policy(row.getBindingKey(), row.getNodeId(), row.getRevision(), row.getRetentionDays(),
            row.getEnabled() == 1, row.getNextDue(), row.getScanAfter());
    }
}
