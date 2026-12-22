package io.github.lunasaw.voglander.web.config;

import static io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore.Definition.PROTOCOL_LAB_ENABLED;
import static io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore.Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.*;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore.Definition;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore.Value;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsController;
import io.github.lunasaw.voglander.web.api.lab.controller.LabClientController;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

/** Recreate the lab components over the same simulated persistent rows. No plugin operation is dispatched. */
class LabRuntimeWorkflow {
    @TempDir Path home;
    private final EnumMap<Definition, Value> rows = new EnumMap<>(Definition.class);

    private MediaReplay boot(boolean available) throws Exception {
        var store = mock(RuntimeSettingsStore.class);
        when(store.read(any())).thenAnswer(i -> Optional.ofNullable(rows.get(i.getArgument(0))));
        when(store.compareAndSet(any(), anyBoolean(), anyLong())).thenAnswer(i -> {
            assertEquals(PROTOCOL_LAB_ENABLED, i.getArgument(0));
            var saved = rows.get(PROTOCOL_LAB_ENABLED);
            long revision = saved == null ? 0 : saved.version();
            if (revision != i.getArgument(2, Long.class)) return Optional.empty();
            var updated = new Value(i.getArgument(1), revision + 1, Instant.ofEpochSecond(revision + 1));
            rows.put(PROTOCOL_LAB_ENABLED, updated);
            return Optional.of(updated);
        });
        var runtime = new RuntimeSettingsManager(store);
        var auth = mock(AuthService.class);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        var member = new UserDTO();
        member.setId(2L);
        member.setStatus(1);
        when(auth.getUserByToken("synthetic")).thenReturn(admin);
        when(auth.getUserByToken("member")).thenReturn(member);
        var providers = new StaticListableBeanFactory();
        var lab = new ProtocolLabRuntimeSettings(auth, providers.getBeanProvider(LabMediaPushService.class),
            providers.getBeanProvider(LabKeepaliveScheduler.class), providers.getBeanProvider(LabSipClient.class),
            available, home.toString(), runtime);
        var settings = new RuntimeSettingsController(lab, new PythonPluginManagementSettings(runtime, false));

        var push = new LabPushProperties();
        push.setAuto(false);
        var client = new LabClientController();
        setField(client, "clientProps", new VoglanderSipClientProperties());
        setField(client, "serverProps", new VoglanderSipServerProperties());
        setField(client, "labSessionHolder", new LabSessionHolder());
        setField(client, "pushProps", push);
        setField(client, "labMediaPushService", mock(LabMediaPushService.class));

        class Guards extends InterceptorRegistry {
            HandlerInterceptor guard() {
                lab.addInterceptors(this);
                return (HandlerInterceptor) getInterceptors().get(0);
            }
        }
        var mvc = MockMvcBuilders.standaloneSetup(lab, settings, client)
            .addInterceptors(new Guards().guard())
            .addMappedInterceptors(new String[]{"/api/v1/**"}, new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(new TraceFilter(), new RepeatableFilter()).build();
        var replay = new MediaReplay(mvc);
        replay.bind("memberToken", "member");
        return replay;
    }

    void rejectedWritesPreserveDefaults() throws Exception {
        var replay = boot(true);
        for (int n = 9; n <= 13; n++) replay.run(9147861, n);
        for (int n : List.of(2, 9, 10, 11)) replay.run(9147900, n);
        replay.run(9147909, 2);
        for (int n : List.of(18, 19, 20, 21, 25)) replay.run(9147962, n);
        for (int n : List.of(2, 3, 4, 7, 11, 12, 13, 14, 15)) replay.run(9147972, n);
        for (int n : List.of(2, 3, 9, 10, 11, 12, 19, 20)) replay.run(9147974, n);
        assertTrue(rows.isEmpty());
        replay.verify(32, 6, 122);
    }

    void bothEntryPointsShareVersionsAcrossRestart() throws Exception {
        // Read-only companion row required by the aggregate GET. Only the protocol flag may be changed.
        var companion = new Value(true, 3, Instant.EPOCH);
        rows.put(PYTHON_PLUGIN_MANAGEMENT_ENABLED, companion);
        var before = boot(true);
        for (int n = 2; n <= 23; n++) before.run(9147976, n);
        var saved = rows.get(PROTOCOL_LAB_ENABLED);
        assertFalse(saved.enabled());
        assertEquals(3, saved.version());
        before.verify(22, 6, 87);

        var after = boot(true);
        for (int n : List.of(2, 3, 4, 5, 11, 12)) after.run(9147981, n);
        assertSame(saved, rows.get(PROTOCOL_LAB_ENABLED));
        for (int n : List.of(2, 6, 7, 8, 10)) after.run(9147990, n);
        assertTrue(rows.get(PROTOCOL_LAB_ENABLED).enabled());
        assertEquals(4, rows.get(PROTOCOL_LAB_ENABLED).version());
        assertSame(companion, rows.get(PYTHON_PLUGIN_MANAGEMENT_ENABLED));
        after.verify(11, 6, 43);
    }

    void cannotEnableMissingDependency() throws Exception {
        var replay = boot(false);
        for (int n = 2; n <= 8; n++) replay.run(9147994, n);
        assertTrue(rows.isEmpty());
        replay.verify(7, 5, 29);
    }

    void persistedSettingSupersedesLegacyFlagWithoutMutatingIt() throws Exception {
        var flag = Files.createDirectories(home.resolve(".voglander")).resolve("protocol-lab-enabled");
        Files.writeString(flag, Boolean.FALSE.toString());
        var replay = boot(true);
        for (int n = 2; n <= 10; n++) replay.run(9147995, n);
        assertEquals(Boolean.FALSE.toString(), Files.readString(flag));
        assertTrue(rows.get(PROTOCOL_LAB_ENABLED).enabled());
        assertEquals(1, rows.get(PROTOCOL_LAB_ENABLED).version());
        replay.verify(9, 4, 37);
    }
}
