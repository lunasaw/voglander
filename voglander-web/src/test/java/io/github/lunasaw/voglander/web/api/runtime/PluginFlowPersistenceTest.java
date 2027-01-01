package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager;
import io.github.lunasaw.voglander.manager.service.BizTaskService;
import io.github.lunasaw.voglander.repository.domain.task.BizTaskExecutionQueryCondition;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.vision.*;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.*;
import io.github.lunasaw.voglander.service.sse.BusinessTaskSseEventListener;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.service.vision.orchestration.FlowGraphSamples;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;

/** SQL is rendered for each dialect without a connection, clock or live database. */
class PluginFlowPersistenceTest {
    private final VisionPluginFlowMapper flows = mock(VisionPluginFlowMapper.class);
    private final VisionOrchestrationMapper roots = mock(VisionOrchestrationMapper.class);
    private final VisionOrchestrationRevisionMapper revisions = mock(VisionOrchestrationRevisionMapper.class);
    private final VisionTemplateMapper cameras = mock(VisionTemplateMapper.class);
    private final VisionPipelineTaskMapper tasks = mock(VisionPipelineTaskMapper.class);
    private final VisionPipelineStateMapper states = mock(VisionPipelineStateMapper.class);
    private final VisionPluginFlowManager manager = new VisionPluginFlowManager(flows, roots, revisions, cameras, tasks, states);
    private final String id = FlowGraphSamples.detail("Capture").getJSONObject("task").getString("taskId");

    @Test
    void adminIsAlwaysCheckedAgainstTheActiveSiteUserAndAnExactCameraPair() {
        when(flows.administrator()).thenReturn(1, 0);
        assertFalse(manager.enabled(2));
        assertTrue(manager.enabled(1));
        assertFalse(manager.enabled(1));
        var t = FlowGraphSamples.detail("Capture").getJSONObject("task");
        var c = new VisionTemplateMapper.Camera(t.getString("deviceId"), t.getString("channelId"),
            t.getString("deviceName"), t.getString("channelName"), true);
        when(flows.channels()).thenReturn(List.of(c, new VisionTemplateMapper.Camera(c.deviceId(), c.channelId(),
            c.deviceName(), c.channelName(), false)));
        assertEquals(1, manager.channels().size());
        when(cameras.camera(any(), any())).thenReturn(c);
        assertTrue(manager.online(c.deviceId(), c.channelId()));
        assertFalse(manager.online(c.deviceId(), c.channelId() + "2"));
        assertFalse(manager.online(c.deviceId(), "unknown/channel"));
        var delegated = mock(VisionPipelineTaskMapper.class, CALLS_REAL_METHODS);
        when(delegated.designer(id)).thenReturn(1);
        when(delegated.activeDesigner(id)).thenReturn(0, 1);
        assertFalse(delegated.hasAccess(id));
        assertTrue(delegated.hasAccess(id));
        verify(delegated, never()).owner(any());
        verify(delegated, never()).livePermissions(any(), any(), anyLong(), any());
    }

    @Test
    void immutablePublicationRetainsBothHashesAndRejectsConflictingRevision() {
        var d = FlowGraphSamples.detail("Metric");
        String name = d.getJSONObject("task").getString("taskName");
        var plan = new PluginFlowCompiler().compile(d.getJSONObject("graph").toJSONString());
        var release = new VisionOrchestrationManager.Release("1", "root", d.getJSONObject("task").getString("releaseId"),
            1, plan.normalizedGraphJson(), plan.graphSha256(), plan.planJson(), plan.planSha256());
        when(roots.insert(any(VisionOrchestrationDO.class))).thenReturn(1);
        when(revisions.insert(any(VisionOrchestrationRevisionDO.class))).thenReturn(1);
        manager.reserveCreation();
        assertEquals(release, manager.publish(release, name));
        var ordered = inOrder(cameras, roots, revisions);
        ordered.verify(cameras).lockPublisher();
        ordered.verify(cameras).reserveWriter();
        var root = ArgumentCaptor.forClass(VisionOrchestrationDO.class);
        var revision = ArgumentCaptor.forClass(VisionOrchestrationRevisionDO.class);
        ordered.verify(roots).insert(root.capture());
        ordered.verify(revisions).insert(revision.capture());
        assertEquals(TaskConstant.VISION_PLUGIN_FLOW_KEY, root.getValue().getOwnerType());
        assertEquals(release.releaseId(), root.getValue().getPublishedRevisionId());
        assertEquals(release.planSha256(), revision.getValue().getPlanSha256());
        assertEquals(release.graphSha256(), revision.getValue().getGraphSha256());
        when(flows.published("1", release.releaseId())).thenReturn(new VisionOrchestrationRevisionMapper.Snapshot("1",
            "other", release.releaseId(), 1, release.graph(), release.graphSha256(), release.plan(), release.planSha256()));
        assertThrows(VisionOrchestrationManager.RevisionConflict.class, () -> manager.publish(release, name));
        verify(roots, times(1)).insert(any(VisionOrchestrationDO.class));
    }

    @Test
    void resultWriteRequiresLiveLeaseCheckpointAssetAndCurrentFencingToken() {
        var claim = new VisionPipelineExecutionManager.Claim(id, "execution", 2, 1, "synthetic");
        var at = LocalDateTime.of(2027, 1, 1, 0, 0);
        Runnable save = () -> manager.saveResult(claim, "frame", "store", Boolean.TRUE.toString(), at);
        assertThrows(VisionPipelineExecutionManager.LostClaim.class, save::run);
        when(tasks.lockOwned(eq(id), eq("execution"), eq("synthetic"), eq(2), eq(1L), any())).thenReturn(1);
        assertThrows(VisionPipelineExecutionManager.AccessRevoked.class, save::run);
        when(tasks.activeDesigner(id)).thenReturn(1);
        var task = new VisionPipelineTaskDO();
        task.setLatestAssetId("asset");
        task.setPlanSha256("b".repeat(64));
        when(tasks.selectById(id)).thenReturn(task);
        assertThrows(VisionPipelineExecutionManager.LostClaim.class, save::run);
        when(flows.checkpoint(id, "execution", 2, "frame", "asset", task.getPlanSha256())).thenReturn(1);
        assertThrows(VisionPipelineExecutionManager.LostClaim.class, save::run);
        verifyNoInteractions(states);
        when(tasks.canRecover(eq(id), eq("frame"), eq("asset"), any())).thenReturn(1);
        when(states.insert(any(VisionPipelineStateDO.class))).thenReturn(1);
        save.run();
        var pending = ArgumentCaptor.forClass(VisionPipelineStateDO.class);
        verify(states).insert(pending.capture());
        var latest = pending.getValue();
        assertEquals(2, latest.getFencingToken());
        assertEquals("flowResult", latest.getStateKey());
        when(states.selectByIdentity(id, "store", "flowResult")).thenReturn(latest);
        save.run();
        latest.setFencingToken(3L);
        assertThrows(VisionPipelineExecutionManager.LostClaim.class, save::run);
        verify(states, never()).updateCas(any());
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void publicReadControlRetryImageAndSseStayIsolatedEvenForTaskAdministrators() {
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(config, "task"), BizTaskDO.class);
        var storage = mock(BizTaskService.class);
        var business = new BizTaskManager();
        ReflectionTestUtils.setField(business, "bizTaskService", storage);
        ReflectionTestUtils.setField(business, "bizTaskAssembler", mock(BizTaskAssembler.class));
        var user = new UserDTO();
        user.setId(1L);
        user.setPermissions(List.of(TaskConstant.PERMISSION_CONTROL, TaskConstant.PERMISSION_QUERY));
        var auth = new BusinessTaskAuthorizationService();
        business.getByTaskId(id, auth.queryScope(user, null));
        business.getForManualRetry(id, auth.controlLookupScope(user));
        var captured = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(storage, times(2)).getOne(captured.capture());
        for (var query : captured.getAllValues()) {
            assertTrue(query.getSqlSegment().contains("biz_key NOT IN"), query.getSqlSegment());
            assertTrue(query.getParamNameValuePairs().containsValue(TaskConstant.VISION_PLUGIN_FLOW_KEY));
            assertTrue(query.getParamNameValuePairs().containsValue(TaskConstant.VISION_TEMPLATE_KEY));
        }
        var asset = new ImageAssetDTO();
        asset.setOwnerType("VISION_PIPELINE");
        asset.setOwnerId(id);
        var images = spy(new ImageAssetManager());
        doReturn(asset).when(images).getByAssetId("frame");
        assertNull(images.getByAssetId("frame", null, null));
        assertSame(asset, images.getByAssetId("frame", "VISION_PIPELINE", id));
        var bus = mock(SseEventBus.class);
        var event = new BusinessTaskSseEvent();
        event.setTaskId(id);
        event.setTopic("task");
        event.setTaskType("VISION_PIPELINE");
        new BusinessTaskSseEventListener(bus).onCommitted(event);
        verifyNoInteractions(bus);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "mysql", "postgresql"})
    void privateSqlAppliesVisibilityBeforePagingAndKeepsProgressSeparate(String database) throws Exception {
        var config = new Configuration();
        config.setDatabaseId(database);
        config.addMapper(VisionPluginFlowMapper.class);
        var rows = config.getMappedStatement(VisionPluginFlowMapper.class.getName() + ".rows");
        var page = rows.getBoundSql(Map.of("before", id, "active", false, "limit", 100)).getSql();
        assertTrue(page.contains("t.task_id < ?") && page.contains("NULL AS graph_json") && page.contains("NULL AS payload"));
        var detail = rows.getBoundSql(Map.of("taskId", id, "active", false, "limit", 1)).getSql();
        assertTrue(detail.contains("v.graph_json") && detail.contains("t.payload"));
        var active = rows.getBoundSql(Map.of("active", true, "limit", 100)).getSql();
        assertTrue(active.contains("CANCELLING") && active.contains("t.payload"));
        assertTrue(active.contains("v.plan_sha256=p.plan_sha256") && active.contains("o.owner_id='1'"));
        assertTrue(active.contains("VISION_PERSON_TEMPLATE") && active.contains("VISION_PLUGIN_FLOW"));
        assertEquals(database.equals("postgresql"), active.contains("CAST(p.latest_frame_at AS TIMESTAMP)"));
        var checkpoint = config.getMappedStatement(VisionPluginFlowMapper.class.getName() + ".checkpoint")
            .getBoundSql(Map.of()).getSql();
        assertTrue(checkpoint.contains("c.fencing_token <= ?") && checkpoint.contains("c.checkpoint_status='READY'")
            && checkpoint.contains("c.input_sha256=?") && checkpoint.contains("c.execution_id=?"), checkpoint);
        var live = config.getMappedStatement(VisionPluginFlowMapper.class.getName() + ".live").getBoundSql(Map.of()).getSql();
        assertEquals(database.equals("sqlite"), live.contains("julianday(lease_until)"));
        assertTrue(live.contains("t.schedule_version=e.schedule_version") && live.contains("p.fencing_token=e.attempt_count"));
        for (var type : List.of(BizTaskMapper.class, BizTaskExecutionMapper.class)) {
            String resource = "mapper/" + type.getSimpleName() + ".xml";
            try (var stream = Resources.getResourceAsStream(resource)) {
                new XMLMapperBuilder(stream, config, resource, config.getSqlFragments()).parse();
            }
        }
        var condition = new BizTaskExecutionQueryCondition();
        condition.setGlobalScope(true);
        condition.setExcludedPrivateTaskType(TaskConstant.PRIVATE_VISION_PLUGIN_TYPE);
        for (var statement : List.of("selectPageWithScope", "selectByExecutionIdWithScope")) {
            var sql = config.getMappedStatement(BizTaskExecutionMapper.class.getName() + "." + statement)
                .getBoundSql(Map.of("condition", condition)).getSql();
            assertTrue(sql.contains("t.biz_key NOT IN ('VISION_PERSON_TEMPLATE','VISION_PLUGIN_FLOW')"));
        }
        var progress = config.getMappedStatement(BizTaskMapper.class.getName() + ".mirrorExecutionProgress")
            .getBoundSql(Map.of()).getSql();
        assertTrue(progress.contains("biz_key='VISION_PLUGIN_FLOW'") && progress.contains("THEN version ELSE version+1 END"));
    }
}
