package io.github.lunasaw.voglander.web.config;

import static io.github.lunasaw.zlm.entity.ServerResponse.success;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.auth.ZlmHookAuthService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.impl.PushProxyZlmWrapperServiceImpl;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.impl.StreamProxyZlmWrapperServiceImpl;
import io.github.lunasaw.voglander.manager.assembler.PushProxyAssembler;
import io.github.lunasaw.voglander.manager.assembler.StreamProxyAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.PushProxyService;
import io.github.lunasaw.voglander.manager.service.StreamProxyService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.service.stream.ProxyPlaybackService;
import io.github.lunasaw.voglander.service.stream.impl.PushProxyBizServiceImpl;
import io.github.lunasaw.voglander.service.stream.impl.StreamProxyBizServiceImpl;
import io.github.lunasaw.voglander.web.api.zlm.ProxyPlaybackController;
import io.github.lunasaw.voglander.web.api.zlm.PushProxyController;
import io.github.lunasaw.voglander.web.api.zlm.StreamProxyController;
import io.github.lunasaw.voglander.web.api.zlm.assembler.PushProxyWebAssembler;
import io.github.lunasaw.voglander.web.api.zlm.assembler.StreamProxyWebAssembler;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.StreamKey;
import io.github.lunasaw.zlm.entity.StreamProxyItem;
import io.github.lunasaw.zlm.entity.StreamPusherItem;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** One in-memory store per scenario. Playback and deletion use the key registered by the real add callback. */
@SpringJUnitWebConfig(ProxyMockContractTest.Config.class)
@TestPropertySource(properties = {"zlm.enable=true", "zlm.hook-enable=true", "token.header=Authorization",
    "voglander.stream-proxy.scheduled-sync.enabled=false"})
class ProxyMockContractTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, JwtAuthInterceptor.class, SameUrlDataInterceptor.class, GlobalExceptionHandler.class,
        StreamProxyController.class, StreamProxyWebAssembler.class, StreamProxyBizServiceImpl.class,
        StreamProxyManager.class, StreamProxyAssembler.class, StreamProxyZlmWrapperServiceImpl.class,
        PushProxyController.class, PushProxyWebAssembler.class, PushProxyBizServiceImpl.class,
        PushProxyManager.class, PushProxyAssembler.class, PushProxyZlmWrapperServiceImpl.class,
        ProxyPlaybackController.class, ProxyPlaybackService.class, ZlmApiController.class, ZlmRequestBindingConfig.class,
        ZlmHookAuthService.class, VoglanderZlmHookServiceImpl.class})
    static class Config {
        @Bean AsyncTaskExecutor zlmTaskExecutor() { return Runnable::run; }
    }

    @MockitoBean NodeService nodes;
    @MockitoBean NodeSupplier supplier;
    @MockitoBean MediaNodeManager media;
    @MockitoBean MediaSessionManager sessions;
    @MockitoBean StreamProxyService pulls;
    @MockitoBean PushProxyService pushes;
    @MockitoBean CacheManager cache;
    @MockitoBean AuthService auth;
    @MockitoBean RedisCache redis;

    private ProxyRows rows;
    private ExternalApiReplay replay;
    private final List<String> commands = new ArrayList<>();
    private StreamKey active;
    private int absenceChecks;

    boolean verifyExport() { return false; }

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) throws Exception {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of("Media:StreamProxy:Edit", "Media:StreamProxy:Play"));
        when(auth.getUserByToken("synthetic")).thenReturn(admin);
        rows = new ProxyRows(pulls, pushes);
        var mvc = MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new TraceFilter(), new RepeatableFilter()).build();
        replay = new ExternalApiReplay(mvc, verifyExport(), "proxy-287.json",
            "f15eec65f32b7df01a853272eeeba6a89e5701953d7d8140d9e522fbea4d5dad", 86);
    }

    @Test void pullCrud() throws Exception { run(9147915, 2, 11, 7, 31); }
    @Test void pushCrud() throws Exception { run(9147916, 2, 11, 7, 31); }
    @Test void pullMissing() throws Exception { run(9147929, 2, 7, 5, 18); }
    @Test void pushMissing() throws Exception { run(9147930, 2, 15, 9, 42); }
    @Test void pullExtension() throws Exception { run(9147932, 2, 13, 7, 38); }
    @Test void pushEdit() throws Exception { run(9148035, 5, 11, 5, 21); }

    @Test
    void pullPlayback() throws Exception {
        run(9148034, 5, 19, 8, 45);
        assertEquals(List.of("addStreamProxy", "pause:true", "pause:false", "position:45",
            "speed:2.0", "delStreamProxy"), commands);
        assertEquals(2, absenceChecks);
    }

    @Test
    void pushStop() throws Exception {
        run(9148036, 5, 13, 6, 27);
        assertEquals(List.of("addStreamPusherProxy", "delStreamPusherProxy"), commands);
    }

    private void run(int scenario, int first, int last, int distinct, int assertions) throws Exception {
        ZlmNode node = null;
        if (first == 5) {
            var fixture = replay.body(scenario, 2);
            node = fixture.toJavaObject(ZlmNode.class);
            var target = fixture.toJavaObject(MediaNodeDTO.class);
            target.setStatus(1);
            when(media.getDTOByServerId(node.getServerId())).thenReturn(target);
            when(nodes.getAvailableNode(node.getServerId())).thenReturn(node);
        }
        var selected = node;
        var now = LocalDateTime.of(2026, 1, 1, 0, 0);
        try (var sdk = mockStatic(ZlmRestService.class, i -> {
            assertNotNull(selected);
            assertEquals(selected.getHost(), i.getArgument(0));
            assertEquals(selected.getSecret(), i.getArgument(1));
            return invoke(i.getMethod().getName(), i.getArguments());
        }); var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(now);
            for (int step = first; step <= last; step++) {
                String handler = replay.run(scenario, step);
                rows.verifyRead(handler, replay.lastResponse());
            }
            if (scenario != 9148034 && scenario != 9148036) sdk.verifyNoInteractions();
        }
        int count = last - first + 1;
        verify(auth, times(count - (scenario == 9148034 ? 1 : 0))).getUserByToken("synthetic");
        assertNull(active);
        rows.assertClosed(scenario == 9147929 || scenario == 9147930 ? 0 : 1);
        replay.verify(count, distinct, assertions);
    }

    private Object invoke(String op, Object[] args) {
        return switch (op) {
            case "addStreamProxy" -> {
                var input = (StreamProxyItem) args[2];
                yield start(op, input.getVHost() + "/" + input.getApp() + "/" + input.getStream());
            }
            case "addStreamPusherProxy" -> {
                var input = (StreamPusherItem) args[2];
                assertEquals("out", input.getStream());
                assertEquals("rtmp://127.0.0.1:19359/live/out", input.getDstUrl());
                yield start(op, "push-synthetic");
            }
            case "delStreamProxy", "delStreamPusherProxy" -> {
                assertEquals(active.getKey(), args[2]);
                commands.add(op);
                active = null;
                var deleted = new StreamKey.StringDelFlag();
                deleted.setFlag("true");
                yield success(deleted);
            }
            case "doApi" -> {
                assertEquals("/index/api/listStreamProxy", args[2]);
                assertNull(active);
                absenceChecks++;
                yield JSON.toJSONString(success(List.of()));
            }
            case "getApiList" -> {
                assertNotNull(active);
                yield success(List.of("/index/api/pauseStream", "/index/api/seekStream", "/index/api/setStreamSpeed"));
            }
            case "doApiJson" -> {
                var fields = JSON.parseObject((String) args[3]);
                assertEquals(active.getKey(), fields.getString("vhost") + "/" + fields.getString("app")
                    + "/" + fields.getString("stream"));
                var field = switch ((String) args[2]) {
                    case "/index/api/pauseStream" -> "pause";
                    case "/index/api/seekStream" -> "position";
                    case "/index/api/setStreamSpeed" -> "speed";
                    default -> throw new AssertionError(args[2]);
                };
                commands.add(field + ":" + fields.get(field));
                yield JSON.toJSONString(success(null));
            }
            default -> throw new AssertionError(op);
        };
    }

    private Object start(String operation, String key) {
        assertNull(active);
        commands.add(operation);
        active = new StreamKey();
        active.setKey(key);
        return success(active);
    }

    /** Private v4 business scenarios, explicitly selected by the Mock-only acceptance manifest. */
    static class MediaMockContractIT extends MediaWorkflow {
        @Override
        @Test
        void topologyConflict() throws Exception {
            super.topologyConflict();
        }

        @Override
        @Test
        void planAndRestoreTopology() throws Exception {
            super.planAndRestoreTopology();
        }

        @Override
        @Test
        void invalidPlayback() throws Exception {
            super.invalidPlayback();
        }

        @Override
        @Test
        void liveAndTalkBoundaries() throws Exception {
            super.liveAndTalkBoundaries();
        }

        @Override
        @Test
        void liveReferencesAndOfflineHook() throws Exception {
            super.liveReferencesAndOfflineHook();
        }

        @Override
        @Test
        void playbackSessionAndControls() throws Exception {
            super.playbackSessionAndControls();
        }

        @Override
        @Test
        void talkAdmissionAudioAndRelease() throws Exception {
            super.talkAdmissionAudioAndRelease();
        }
    }

    static class LabClientMockContractIT extends LabClientWorkflow {
        @Override
        @Test
        void anonymousRequestsCannotDispatch() throws Exception {
            super.anonymousRequestsCannotDispatch();
        }

        @Override
        @Test
        void clientDispatchAndMissingInvite() throws Exception {
            super.clientDispatchAndMissingInvite();
        }

        @Override
        @Test
        void registerPublishAndUnregister() throws Exception {
            super.registerPublishAndUnregister();
        }

        @Override
        @Test
        void platformTimelineMediaAndDisable() throws Exception {
            super.platformTimelineMediaAndDisable();
        }

        @Override
        @Test
        void pushProcessStatusAndStop(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
            super.pushProcessStatusAndStop(tmp);
        }

        @Override
        @Test
        void playbackCommandReadback() throws Exception {
            super.playbackCommandReadback();
        }

        @Override
        @Test
        void ptzPresetsAndCatalogSubscription() throws Exception {
            super.ptzPresetsAndCatalogSubscription();
        }

        @Override
        @Test
        void alarmsConfigGuardAndRecordQuery() throws Exception {
            super.alarmsConfigGuardAndRecordQuery();
        }
    }

    static class LabRuntimeMockContractIT extends LabRuntimeWorkflow {
        @Override
        @Test
        void rejectedWritesPreserveDefaults() throws Exception {
            super.rejectedWritesPreserveDefaults();
        }

        @Override
        @Test
        void bothEntryPointsShareVersionsAcrossRestart() throws Exception {
            super.bothEntryPointsShareVersionsAcrossRestart();
        }

        @Override
        @Test
        void cannotEnableMissingDependency() throws Exception {
            super.cannotEnableMissingDependency();
        }

        @Override
        @Test
        void persistedSettingSupersedesLegacyFlagWithoutMutatingIt() throws Exception {
            super.persistedSettingSupersedesLegacyFlagWithoutMutatingIt();
        }
    }
}
