package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VisionPlanExecutionScopeTest {
    private static final String SITE = "shape-lab";
    private static final String PLAN = "vplan_" + "a".repeat(32);
    private static final String TASK = "shape-task";
    private static final VisionPlanExecutionScope.Assignment ROW =
        new VisionPlanExecutionScope.Assignment(SITE, PLAN, 7, TASK, "run-one", 1);

    @TempDir Path dir;
    private final UserDTO actor = new UserDTO();
    private SQLiteDataSource fixture;
    private VisionPluginTaskEventAccess access;

    @BeforeEach void setUp() throws Exception {
        String url = "jdbc:sqlite:" + dir.resolve("synthetic.db");
        fixture = new SQLiteDataSource();
        fixture.setUrl(url);
        try (var c = fixture.getConnection(); var s = c.createStatement()) {
            s.execute("CREATE TABLE tb_biz_task(task_id, organization_id, task_type, owner_type, owner_id)");
            s.execute("INSERT INTO tb_biz_task VALUES ('shape-task','shape-lab','VISION_PLUGIN','USER','7')");
            s.execute("CREATE TABLE tb_vision_plugin_task_binding(site_key,task_id,owner_id INTEGER)");
            s.execute("INSERT INTO tb_vision_plugin_task_binding VALUES ('shape-lab','shape-task',7)");
        }
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        var reads = new SQLiteDataSource(config);
        reads.setUrl(url);
        var runtime = new VisionPluginRuntimeTask(reads, Clock.systemUTC(), SITE,
            (site, plugin, version, profile, detector) -> { throw new AssertionError("unexpected bind"); });
        access = new NativeVisionPluginTaskReadAccess().nativeVisionPluginTaskEvents(runtime, SITE);
        actor.setId(7L);
        actor.setStatus(1);
        actor.setPermissions(List.of(TaskConstant.PERMISSION_QUERY));
    }

    private VisionPlanExecutionScope resolver(VisionPlanExecutionScope.CurrentAssignments provider) {
        return new VisionPlanExecutionScope(SITE, provider, access);
    }

    @Test void currentAssignmentUsesAuthenticatedOwnerAndNativeReadPolicy() throws Exception {
        var scope = resolver((site, plan, owner) -> {
            assertEquals(SITE, site);
            assertEquals(PLAN, plan);
            assertEquals(7L, owner);
            return Optional.of(ROW);
        });
        assertEquals(Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask(SITE, TASK)), scope.resolve(actor, PLAN));
        try (var c = fixture.getConnection(); var s = c.createStatement()) {
            s.executeUpdate("UPDATE tb_biz_task SET owner_id='8'");
        }
        assertTrue(scope.resolve(actor, PLAN).isEmpty());
    }

    @Test void missingProviderHeldPlanAndUnavailableStoreHaveNoScope() {
        var beans = new StaticListableBeanFactory();
        var absent = new NativeVisionPluginTaskReadAccess().visionPlanExecutionScope(SITE,
            beans.getBeanProvider(VisionPlanExecutionScope.CurrentAssignments.class), access);
        assertTrue(absent.resolve(actor, PLAN).isEmpty());
        assertTrue(resolver((s,p,o) -> Optional.empty()).resolve(actor, PLAN).isEmpty());
        assertTrue(resolver((s,p,o) -> { throw new SQLException(); }).resolve(actor, PLAN).isEmpty());
    }

    @Test void checksActorAndPlanBeforeConsultingAssignments() {
        var scope = resolver((s,p,o) -> { throw new AssertionError("unexpected lookup"); });
        assertTrue(scope.resolve(actor, TASK).isEmpty());
        actor.setPermissions(List.of());
        assertTrue(scope.resolve(actor, PLAN).isEmpty());
        actor.setPermissions(List.of(TaskConstant.PERMISSION_QUERY));
        actor.setStatus(0);
        assertTrue(scope.resolve(actor, PLAN).isEmpty());
    }

    @Test void ignoresForeignAndInvalidSnapshots() {
        for (var row : List.of(
            new VisionPlanExecutionScope.Assignment("other",PLAN,7,TASK,"run-one",1),
            new VisionPlanExecutionScope.Assignment(SITE,PLAN,8,TASK,"run-one",1),
            new VisionPlanExecutionScope.Assignment(SITE,"vplan_"+"b".repeat(32),7,TASK,"run-one",1),
            new VisionPlanExecutionScope.Assignment(SITE,PLAN,7,TASK,"run-one",0),
            new VisionPlanExecutionScope.Assignment(SITE,PLAN,7,TASK,"",1))) {
            assertTrue(resolver((s,p,o) -> Optional.of(row)).resolve(actor, PLAN).isEmpty());
        }
    }

    @Test void discardsSupersededOrStaleAssignmentAcrossNativeAuthorization() {
        for (var next : List.of(Optional.<VisionPlanExecutionScope.Assignment>empty(),
            Optional.of(new VisionPlanExecutionScope.Assignment(SITE,PLAN,7,TASK,"run-two",2)),
            Optional.of(new VisionPlanExecutionScope.Assignment(SITE,PLAN,7,TASK,"run-one",2)))) {
            var calls = new AtomicInteger();
            assertTrue(resolver((s,p,o) -> calls.getAndIncrement() == 0 ? Optional.of(ROW) : next)
                .resolve(actor, PLAN).isEmpty());
            assertEquals(2, calls.get());
        }
    }
}
