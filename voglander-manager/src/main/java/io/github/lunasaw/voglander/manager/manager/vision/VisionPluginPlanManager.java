package io.github.lunasaw.voglander.manager.manager.vision;

import io.github.lunasaw.voglander.repository.vision.VisionPluginEventStore;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Owner-private held plans share the event sequence lock but never create a runtime task. */
public final class VisionPluginPlanManager {
    private static final int MAX_OWNER_PLANS = 200;
    private final VisionPluginEventManager events;
    private final VisionPluginEventStore store;

    public VisionPluginPlanManager(VisionPluginEventManager events) {
        this.events = events;
        this.store = events.store();
    }

    public record Publication(String plugin, String version, String zip, String manifest, String report, String profiles, String images) {}
    public record Request(String title, String plugin, String version, String detector, String profile, String region, String regionVersion) {}
    public record Plan(String id, Request request, String label) {}
    public record Outcome(Plan plan, boolean created) {}

    private static Publication publication(VisionPluginEventStore.Publication row) {
        return new Publication(row.plugin(), row.version(), row.zip(), row.manifest(), row.report(), row.profiles(), row.images());
    }

    private static Plan plan(VisionPluginEventStore.Plan row) {
        return new Plan(row.id(), new Request(row.title(), row.plugin(), row.version(), row.detector(),
            row.profile(), row.region(), row.regionVersion()), row.label());
    }

    public List<Publication> catalog(String site) throws SQLException {
        return store.catalog(site).stream().map(VisionPluginPlanManager::publication).toList();
    }

    public List<Plan> list(String site, long owner, int limit) throws SQLException {
        return store.plans(site, owner, limit).stream().map(VisionPluginPlanManager::plan).toList();
    }

    public Optional<Plan> detail(String site, long owner, String task) throws SQLException {
        return Optional.ofNullable(store.detail(site, owner, task)).map(VisionPluginPlanManager::plan);
    }

    public Outcome create(String site, long owner, String key, String digest, Request req, Clock clock,
                          Function<Publication, String> verifiedImage, BiFunction<String, String, Optional<String>> region,
                          BiFunction<Integer, String, ? extends RuntimeException> refused) throws SQLException {
        return events.write(rows -> {
            var existing = rows.existing(site, owner, key);
            if (existing != null) {
                if (!digest.equals(existing.digest())) throw refused.apply(409, "TASK_REQUEST_CONFLICT");
                return new Outcome(plan(existing), false);
            }
            if (rows.planCount(site, owner) >= MAX_OWNER_PLANS) throw refused.apply(409, "PRIVATE_PLAN_CAPACITY_REACHED");
            if (verifiedImage == null) throw refused.apply(503, "TRUSTED_CPU_CATALOG_UNAVAILABLE");
            var registry = rows.published(site, req.plugin, req.version);
            if (registry == null) throw refused.apply(409, "PUBLISHED_CPU_SELECTION_UNAVAILABLE");
            String image = verifiedImage.apply(publication(registry));
            String label = req.region == null ? null : region.apply(req.region, req.regionVersion)
                .orElseThrow(() -> refused.apply(409, "REGION_CATALOG_MISMATCH"));
            String id = "vplan_" + UUID.randomUUID().toString().replace("-", "");
            var row = new VisionPluginEventStore.Plan(id, req.title, req.plugin, req.version, req.detector,
                req.profile, req.region, req.regionVersion, label, digest);
            rows.insertPlan(site, owner, key, row, registry, image, clock.millis());
            return new Outcome(plan(row), true);
        });
    }
}
