package io.github.lunasaw.voglander.manager.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Contract;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager.Draft;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager.Publication;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.CatalogEntry;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.repository.config.SqliteVisionRuntimeSchemaMigrator;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPluginContractMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateDraftMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;

/** Local SQLite file, actual Spring transaction proxies and one independent connection per caller. */
@Timeout(30)
class VisionTemplateDraftManagerTest {
    private static final String OFFICIAL = "builtin-person-presence";
    private static final String COPY = "vtpl_copy";
    private static final String VALIDATION = "b".repeat(64);
    private static final String PROOF = "c".repeat(64);
    private static final Contract PLUGIN = new Contract("pin", "default", "person", "1.0.0",
        "a".repeat(64), "{}", "{}", "d".repeat(64));

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions { }

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate db;
    private VisionOrchestrationManager releases;
    private VisionTemplateDraftManager drafts;
    private VisionTemplateManager templates;
    private String original;

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("versions.db") + "?busy_timeout=5000");
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.63-vision-template.sql")).execute(source);
        db.update("INSERT INTO tb_user(id,username,password) VALUES (31,'operator','-')");
        var cfg = new MybatisConfiguration(new Environment("versions", new SpringManagedTransactionFactory(), source));
        cfg.setDatabaseId("sqlite");
        var types = List.of(VisionOrchestrationMapper.class, VisionOrchestrationRevisionMapper.class,
            VisionPluginContractMapper.class, VisionTemplateDraftMapper.class, VisionTemplateMapper.class,
            VisionTemplateTaskMapper.class);
        types.forEach(cfg::addMapper);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        for (var type : types) context.getBeanFactory().registerSingleton(type.getSimpleName(), session.getMapper(type));
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("runtime",
            Map.of("voglander.vision-runtime.enabled", "true")));
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.getBeanFactory().registerSingleton("businessTasks", mock(BizTaskManager.class));
        context.registerBean(SqliteVisionRuntimeSchemaMigrator.class, () -> new SqliteVisionRuntimeSchemaMigrator(source, true));
        context.register(Transactions.class, VisionTemplateDraftManager.class, VisionOrchestrationManager.class,
            VisionTemplateManager.class);
        context.refresh();
        releases = context.getBean(VisionOrchestrationManager.class);
        templates = context.getBean(VisionTemplateManager.class);
        drafts = context.getBean(VisionTemplateDraftManager.class);
        original = releases.publish("1", OFFICIAL, 0, graph(OFFICIAL, 1), "g1", "plan", "p1", PLUGIN).releaseId();
    }

    @AfterEach
    void close() {
        context.close();
    }

    private static String graph(String id, int revision) {
        return JSONObject.of("id", id, "revision", revision, "displayName", "name-" + revision).toJSONString();
    }

    private static String trial(boolean passed) {
        String key = passed ? "trialDraft" : "trialFailed";
        var fixture = SharedApifox.response("page:VisionPipeline:" + key, "POST",
            "/api/v1/vision/pipeline-templates/drafts/{draftId}/trial");
        return JSON.parseObject(fixture.body()).getJSONObject("data").getJSONObject("trial").toJSONString();
    }

    private Draft copy(String key) {
        return drafts.copy(1, original, "COPY", key.repeat(64), graph(COPY, 1));
    }

    private Draft upgrade(String key) {
        return drafts.copy(1, original, "UPGRADE", key.repeat(64), graph(OFFICIAL, 2));
    }

    private Draft tested(Draft draft) {
        var valid = drafts.recordValidation(1, draft.draftId(), draft.version(), VALIDATION);
        return drafts.recordTrial(1, valid.draftId(), valid.version(), VALIDATION, trial(true), PROOF, true);
    }

    private Draft publish(Draft draft) {
        var content = new Publication(draft.graphJson(), "graph", "plan", "pin", PLUGIN, VALIDATION, PROOF);
        return drafts.publish(1, draft.draftId(), draft.version(), content);
    }

    private static void rejected(ServiceExceptionEnum code, Runnable write) {
        assertEquals(code.getCode(), assertThrows(ServiceException.class, write::run).getCode());
    }

    private static void conflict(Runnable write) {
        rejected(ServiceExceptionEnum.TASK_STATE_CONFLICT, write);
    }

    @Test
    void releaseAndPinLookupDoNotConvertOpaqueRuntimeTimestamps() {
        var initial = releases.published(original);
        db.update("UPDATE tb_vision_orchestration SET create_time='legacy',update_time='legacy'");
        db.update("UPDATE tb_vision_orchestration_revision SET created_at='legacy',published_at='legacy'");
        db.update("UPDATE tb_vision_plugin_contract SET created_at='legacy'");
        assertEquals(initial, releases.published(original));
        assertTrue(releases.matches(PLUGIN));
        var updated = publish(tested(upgrade("1")));
        assertEquals(2, releases.published(updated.publishedReleaseId()).revision());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_contract", Integer.class));
        db.update("UPDATE tb_vision_orchestration_revision SET revoked_at='legacy' WHERE revision_id=?", original);
        assertNull(releases.published(original));
        db.update("UPDATE tb_vision_orchestration SET owner_id='31'");
        assertNull(releases.published(updated.publishedReleaseId()));
        db.update("UPDATE tb_vision_orchestration SET owner_id='1',state='REVOKED'");
        assertNull(releases.published(updated.publishedReleaseId()));
    }

    @Test
    void independentCopySurvivesSourceUpgradeThenUpgradesOnItsOwnRoot() {
        var v1 = releases.published(original);
        var grant = new Grant(31, "d", "c", true, false);
        templates.replace(1, original, grant);
        var copy = copy("1");
        var upgrade = upgrade("2");
        assertEquals(2, drafts.list(1, 1, 1).total());
        assertEquals(1, drafts.list(1, 2, 1).items().size());
        assertTrue(drafts.list(1, 3, 1).items().isEmpty());
        String next = publish(tested(upgrade)).publishedReleaseId();
        assertEquals(next, templates.published());
        assertEquals(v1, releases.published(original));
        assertTrue(templates.released(original));
        assertFalse(templates.selectable(original));
        assertTrue(templates.selectable(next));
        assertEquals(copy, copy("1"));
        assertEquals(copy, drafts.get(1, copy.draftId()));
        assertEquals("PUBLISHED", upgrade("2").state());
        conflict(() -> upgrade("3"));
        conflict(() -> copy("2"));
        var first = publish(tested(copy));
        String copied = first.publishedReleaseId();
        assertEquals(COPY, releases.published(copied).orchestrationId());
        assertTrue(templates.managed(COPY));
        assertTrue(templates.grants(copied).isEmpty());
        assertTrue(templates.grants(next).isEmpty());
        assertTrue(releases.mayUse(releases.published(copied), "1", "d", "c"));
        assertTrue(templates.grants(copied).isEmpty());
        assertFalse(releases.mayUse(releases.published(copied), "31", "d", "c"));
        templates.replace(1, copied, grant);
        var upgradeCopy = drafts.copy(1, copied, "UPGRADE", "4".repeat(64), graph(COPY, 2));
        String copiedNext = publish(tested(upgradeCopy)).publishedReleaseId();
        assertEquals(next, templates.published());
        assertFalse(templates.selectable(copied));
        assertTrue(templates.selectable(copiedNext));
        assertTrue(releases.mayUse(releases.published(copied), "1", "d", "c"));
        assertTrue(releases.mayUse(releases.published(copiedNext), "1", "d", "c"));
        assertTrue(releases.mayUse(releases.published(copied), "31", "d", "c"));
        assertFalse(releases.mayUse(releases.published(copiedNext), "31", "d", "c"));
        assertEquals(List.of(next, original, copiedNext, copied),
            templates.catalog(1).stream().map(CatalogEntry::releaseId).toList());
        assertEquals(List.of(original, copied), templates.catalog(31).stream().map(CatalogEntry::releaseId).toList());
        assertTrue(templates.catalog(31).stream().allMatch(v -> !v.current() && v.canUse() && !v.canReview()));
        assertTrue(drafts.list(1, 1, 20).items().isEmpty());
        assertEquals(first, drafts.get(1, copy.draftId()));
    }

    @Test
    void staleProofEditAndDisabledAdministratorCannotPublish() {
        var d = copy("1");
        var id = d.draftId();
        assertEquals(1, d.version());
        rejected(ServiceExceptionEnum.TASK_PERMISSION_DENIED, () -> drafts.get(31, id));
        rejected(ServiceExceptionEnum.TASK_PERMISSION_DENIED, () -> drafts.save(31, id, 1, d.graphJson()));
        rejected(ServiceExceptionEnum.TASK_NOT_FOUND, () -> drafts.save(1, "missing", 1, d.graphJson()));
        conflict(() -> drafts.save(1, id, 1, graph("another", 1)));
        conflict(() -> drafts.save(1, id, 1, graph(COPY, 2)));
        conflict(() -> publish(d));
        var validated = drafts.recordValidation(1, id, 1, VALIDATION);
        var failed = drafts.recordTrial(1, id, validated.version(), VALIDATION, trial(false), PROOF, false);
        assertEquals("TRIAL_FAILED", failed.state());
        assertEquals(trial(false), failed.trialJson());
        conflict(() -> publish(failed));
        var tested = tested(failed);
        assertEquals(5, tested.version());
        var invalidProof = new Publication(d.graphJson(), "graph", "plan", "pin", PLUGIN, VALIDATION, "e".repeat(64));
        conflict(() -> drafts.publish(1, id, tested.version(), invalidProof));
        var again = drafts.recordValidation(1, id, tested.version(), VALIDATION);
        assertNull(again.trialJson());
        var changed = drafts.save(1, id, again.version(), d.graphJson());
        assertEquals(7, changed.version());
        assertNull(changed.trialJson());
        assertNull(changed.trialDigest());
        assertNull(changed.validationDigest());
        conflict(() -> drafts.recordTrial(1, id, again.version(), VALIDATION, trial(true), PROOF, true));
        conflict(() -> drafts.save(1, id, tested.version(), d.graphJson()));
        conflict(() -> publish(tested));
        assertEquals(changed, drafts.get(1, id));
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        rejected(ServiceExceptionEnum.TASK_PERMISSION_DENIED, () -> drafts.recordValidation(1, id, 7, VALIDATION));
        rejected(ServiceExceptionEnum.TASK_PERMISSION_DENIED, () -> copy("1"));
        assertTrue(templates.catalog(1).isEmpty());
        assertEquals(original, templates.published());
    }

    @Test
    void ownerOnlyOrchestrationWithLookalikeIdNeverEntersTheCatalog() {
        var personal = releases.publish("31", COPY, 0, graph(COPY, 1), "g1", "plan", "p1", PLUGIN);
        assertFalse(templates.managed(COPY));
        assertFalse(templates.released(personal.releaseId()));
        assertTrue(releases.mayUse(personal, "31", "d", "c"));
        assertFalse(releases.mayUse(personal, "1", "d", "c"));
        assertEquals(1, templates.catalog(1).size());
        conflict(() -> copy("1"));
        rejected(ServiceExceptionEnum.TASK_NOT_FOUND, () -> drafts.copy(1, personal.releaseId(),
            "UPGRADE", "2".repeat(64), graph(COPY, 2)));
        assertEquals(0, drafts.list(1, 1, 20).total());
    }

    @Test
    void failedFinalWriteRollsBackNewRevisionAndPointerAndAllowsRetry() {
        var d = tested(upgrade("1"));
        db.execute("""
            CREATE TRIGGER reject_result BEFORE UPDATE OF published_release_id ON tb_vision_template_draft
            BEGIN SELECT RAISE(ABORT,'result unavailable'); END
            """);
        assertThrows(DataAccessException.class, () -> publish(d));
        assertEquals(original, templates.published());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_orchestration_revision", Integer.class));
        assertEquals(d, drafts.get(1, d.draftId()));
        db.execute("DROP TRIGGER reject_result");
        var published = publish(d);
        assertEquals(published, drafts.get(1, d.draftId()));
        assertEquals(published.publishedReleaseId(), templates.published());
        assertEquals(d.version() + 1, published.version());
        assertEquals(d.trialJson(), published.trialJson());
        conflict(() -> drafts.save(1, d.draftId(), published.version(), d.graphJson()));
    }

    @Test
    void concurrentReplaysReturnOneCopyAndOneImmutableRelease() throws Exception {
        var created = race(() -> copy("1"), () -> copy("1"));
        assertEquals(created.get(0), created.get(1));
        assertEquals(1, drafts.list(1, 1, 10).total());
        var d = tested(created.get(0));
        var published = race(() -> publish(d), () -> publish(d));
        assertEquals(published.get(0), published.get(1));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_vision_orchestration_revision", Integer.class));
        var root = db.queryForList("SELECT * FROM tb_vision_orchestration ORDER BY orchestration_id");
        assertEquals(published.get(0), publish(d));
        assertEquals(published.get(0), copy("1"));
        assertEquals(root, db.queryForList("SELECT * FROM tb_vision_orchestration ORDER BY orchestration_id"));
    }

    @Test
    void concurrentUpgradesHaveOneWinnerAndOneIntactConflictingDraft() throws Exception {
        var a = tested(upgrade("1"));
        var b = tested(upgrade("2"));
        var outcomes = race(() -> compete(a), () -> compete(b));
        assertEquals(1, outcomes.stream().filter("PUBLISHED"::equals).count());
        assertEquals(1, outcomes.stream().filter("CONFLICT"::equals).count());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_vision_orchestration_revision", Integer.class));
        var loser = drafts.list(1, 1, 10).items().get(0);
        assertTrue(List.of(a, b).contains(loser));
        var winner = drafts.get(1, loser.equals(a) ? b.draftId() : a.draftId());
        assertEquals(winner.publishedReleaseId(), templates.published());
        assertEquals(2, releases.published(templates.published()).revision());
        conflict(() -> publish(loser));
    }

    private String compete(Draft draft) {
        try {
            return publish(draft).state();
        } catch (ServiceException ex) {
            assertEquals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode(), ex.getCode());
            return "CONFLICT";
        }
    }

    private static <T> List<T> race(Supplier<T> a, Supplier<T> b) throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return a.get(); });
            var second = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return b.get(); });
            return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
