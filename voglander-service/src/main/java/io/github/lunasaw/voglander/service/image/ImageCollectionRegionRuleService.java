package io.github.lunasaw.voglander.service.image;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;

import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore.RuleDO;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.RegionLabel;

/** Persists administrator intent independently of inventory; no dispatch or media is performed here. */
@Service
public class ImageCollectionRegionRuleService {
    private static final String RULE_ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final ImageCollectionRegionRuleStore store;
    private final TianyanRegionCatalog catalog;
    private final ImageCollectionRegionExecutionPolicy policy;
    private final ImageCollectionRegionDispatchStore dispatch;

    public ImageCollectionRegionRuleService(ImageCollectionRegionRuleStore store, TianyanRegionCatalog catalog) {
        this(store, catalog, null, null);
    }

    @Autowired
    public ImageCollectionRegionRuleService(ImageCollectionRegionRuleStore store, TianyanRegionCatalog catalog,
        ImageCollectionRegionExecutionPolicy policy, ImageCollectionRegionDispatchStore dispatch) {
        this.store = store;
        this.catalog = catalog;
        this.policy = policy;
        this.dispatch = dispatch;
    }

    public enum RuleState { ENABLED, DISABLED }
    public enum ExecutionState { SCHEDULER_DISABLED, DISABLED, WAITING_FOR_DEVICES, ELIGIBLE }
    public record Capabilities(boolean schedulerEnabled) {}

    public Capabilities capabilities(long actor) {
        return new Capabilities(policy != null && policy.enabled() && dispatch.ownerAuthorized(actor));
    }

    public record CreateCommand(String taskName, String regionCode, String regionVersion, Integer intervalSeconds) {}

    public record RuleDTO(String ruleId, long ownerId, String taskName, String regionCode, String regionVersion,
                          List<RegionLabel> regionPath, int intervalSeconds, RuleState definitionState, long revision,
                          long createdAtMs, long updatedAtMs, ExecutionState executionState, Long lastEvaluatedAtMs) {}

    public record RulePage(List<RuleDTO> items, String nextCursor) {}

    public RuleDTO create(long owner, String key, CreateCommand input) {
        if (input == null || input.taskName() == null || input.taskName().strip().isEmpty()
            || input.taskName().strip().length() > 160 || input.regionCode() == null
            || !input.regionCode().matches("[0-9]{6}") || input.regionVersion() == null
            || !input.regionVersion().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")
            || input.intervalSeconds() == null || input.intervalSeconds() < 30 || input.intervalSeconds() > 86400) {
            throw new ServiceException(400, "请提供任务名称、行政区划及 30–86400 秒采集间隔");
        }
        String name = input.taskName().strip();
        String hash = hash(IdempotencyKeyValidator.validateRequired(key));
        RuleDO replay = store.findByKey(owner, hash);
        if (replay != null) return replay(replay, input, name);

        if (!catalog.version().equals(input.regionVersion())) {
            throw new ServiceException(409, "区划版本不一致，请重新加载行政区划");
        }
        List<RegionLabel> path = catalog.administrativePath(input.regionCode());
        if (path.isEmpty()) throw new ServiceException(400, "区划代码不在当前目录中");
        long now = System.currentTimeMillis();
        RuleDO row = new RuleDO(UUID.randomUUID().toString(), owner, hash, name, input.regionCode(),
            input.regionVersion(), JSON.toJSONString(path), input.intervalSeconds(), true, 0, now, now);
        try {
            store.insert(row);
        } catch (DuplicateKeyException race) {
            // The INSERT autocommits; re-read after a unique conflict rather than masking a DB failure.
            RuleDO winner = store.findByKey(owner, hash);
            if (winner == null) throw race;
            return replay(winner, input, name);
        }
        return toDTO(row);
    }

    public RuleDTO detail(long owner, String id) {
        requireId(id);
        RuleDO row = store.find(owner, id);
        if (row == null) throw new ServiceException(404, "采集区域规则不存在");
        return toDTO(row);
    }

    public RulePage list(long owner, String after, int limit) {
        if (after != null) requireId(after);
        if (limit < 1 || limit > 100) throw new ServiceException(400, "每页数量须在 1–100");
        List<RuleDO> rows = store.list(owner, after, limit + 1);
        boolean more = rows.size() > limit;
        List<RuleDTO> items = rows.stream().limit(limit).map(this::toDTO).toList();
        return new RulePage(items, more ? items.get(items.size() - 1).ruleId() : null);
    }

    public RuleDTO disable(long owner, String id) {
        requireId(id);
        store.disable(owner, id, System.currentTimeMillis());
        return detail(owner, id);
    }

    private RuleDTO replay(RuleDO row, CreateCommand input, String name) {
        if (!row.taskName().equals(name) || !row.regionCode().equals(input.regionCode())
            || !row.regionVersion().equals(input.regionVersion())
            || row.intervalSeconds() != input.intervalSeconds()) {
            throw new ServiceException(409, "幂等键已用于另一份区域规则配置");
        }
        return toDTO(row);
    }

    private RuleDTO toDTO(RuleDO row) {
        boolean scheduler = policy != null && policy.enabled();
        var eval = scheduler ? dispatch.evaluation(row.ruleId()) : null;
        ExecutionState execution = !row.enabled() ? ExecutionState.DISABLED
            : !scheduler ? ExecutionState.SCHEDULER_DISABLED
            : eval != null && eval.eligible() ? ExecutionState.ELIGIBLE : ExecutionState.WAITING_FOR_DEVICES;
        return new RuleDTO(row.ruleId(), row.ownerId(), row.taskName(), row.regionCode(), row.regionVersion(),
            List.copyOf(JSON.parseArray(row.regionPath(), RegionLabel.class)), row.intervalSeconds(),
            row.enabled() ? RuleState.ENABLED : RuleState.DISABLED, row.revision(), row.createdAtMs(), row.updatedAtMs(), execution, eval == null ? null : eval.evaluatedAtMs());
    }

    private static void requireId(String id) {
        if (id == null || !id.matches(RULE_ID)) throw new ServiceException(400, "规则编号无效");
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
