package io.github.lunasaw.voglander.web.api.business.runtime;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.invokeMethod;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysisController;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** MockMvc contract tests proving Protocol Lab retirement while keeping BusinessSettings runtime & startup contracts green. */
class RuntimeSettingsRetireLabContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path temp;

    @Test
    void runtimeListMatchesNoLabApifoxContractAndRejectsRetiredProtocolLabKey() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("runtime-retire.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql"))
            .execute(ds);
        var jdbc = new JdbcTemplate(ds);
        var manager = new RuntimeSettingsManager(new RuntimeSettingsStore(jdbc));
        var plugins = new PythonPluginManagementSettings(manager, false);
        var auth = mock(AuthService.class);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        var member = new UserDTO();
        member.setId(2L);
        member.setStatus(1);
        when(auth.getUserByToken("admin-token")).thenReturn(admin);
        when(auth.getUserByToken("member-token")).thenReturn(member);

        var mvc = MockMvcBuilders.standaloneSetup(new RuntimeSettingsController(auth, plugins)).build();

        // 1. Anonymous & non-admin denied before disclosing definitions
        mvc.perform(get("/business-settings/runtime"))
            .andExpect(status().isForbidden())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.code").value(403));
        mvc.perform(put("/business-settings/runtime/protocolLabEnabled")
                .header("Authorization", "Bearer member-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":true,\"expectedVersion\":0}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value(403));

        // 2. Default state exposes only pythonPluginManagementEnabled (no protocolLabEnabled)
        mvc.perform(get("/business-settings/runtime")
                .header("Authorization", "Bearer admin-token"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].key").value("pythonPluginManagementEnabled"))
            .andExpect(jsonPath("$.data.items[0].source").value("DEFAULT"))
            .andExpect(jsonPath("$.data.items[0].version").value(0));

        // 3. Seeded DATABASE row matches Apifox no-lab formal mock (17931293) byte-for-byte
        jdbc.update("""
            INSERT INTO tb_business_setting_kv(setting_key, boolean_value, revision, updated_epoch_ms)
            VALUES (?, 0, 1, ?)
            """, "pythonPluginManagementEnabled", java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
        var expectedOff = SharedApifox.response("component:PythonPluginManagementSwitch:off", "GET", "/business-settings/runtime");
        assertEquals(200, expectedOff.status());
        var offRes = mvc.perform(get("/business-settings/runtime")
                .header("Authorization", "Bearer admin-token"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse();
        assertEquals(JSON.readTree(expectedOff.body()), JSON.readTree(offRes.getContentAsString(StandardCharsets.UTF_8)));

        // 4. Retired protocolLabEnabled key returns 404; retired /business-settings/protocol-lab returns 404
        mvc.perform(put("/business-settings/runtime/protocolLabEnabled")
                .header("Authorization", "Bearer admin-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":true,\"expectedVersion\":0}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value(404))
            .andExpect(jsonPath("$.msg").value("未知运行设置"));
        mvc.perform(get("/business-settings/protocol-lab").header("Authorization", "Bearer admin-token"))
            .andExpect(status().isNotFound());

        // 5. Write-then-readback for pythonPluginManagementEnabled still works and stays single-item
        mvc.perform(put("/business-settings/runtime/pythonPluginManagementEnabled")
                .header("Authorization", "Bearer admin-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":true,\"expectedVersion\":1}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.key").value("pythonPluginManagementEnabled"))
            .andExpect(jsonPath("$.data.value").value(true))
            .andExpect(jsonPath("$.data.version").value(2));
        var onRes = mvc.perform(get("/business-settings/runtime")
                .header("Authorization", "Bearer admin-token"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].key").value("pythonPluginManagementEnabled"))
            .andExpect(jsonPath("$.data.items[0].value").value(true))
            .andExpect(jsonPath("$.data.items[0].version").value(2))
            .andReturn().getResponse();
        var onBody = JSON.readTree(onRes.getContentAsString(StandardCharsets.UTF_8));
        assertEquals("DATABASE", onBody.at("/data/items/0/source").asText());
    }

    @Test
    void startupAnalysisOmitsProtocolLabAndKeepsFiveProductionProbes() throws Exception {
        var auth = mock(AuthService.class);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        when(auth.getUserByToken("admin-token")).thenReturn(admin);
        var source = mock(DataSource.class);
        var conn = mock(Connection.class);
        when(source.getConnection()).thenReturn(conn);
        when(conn.isValid(1)).thenReturn(true);
        var nodes = mock(MediaNodeManager.class);
        when(nodes.getEnabledNodes()).thenReturn(List.of());
        var maps = mock(AmapBusinessSettings.class);
        when(maps.routeServiceKey()).thenReturn("");
        var providers = new StaticListableBeanFactory();
        providers.addBean("db", source);
        var analysis = new StartupAnalysis(providers.getBeanProvider(DataSource.class),
            providers.getBeanProvider(StringRedisTemplate.class), nodes, maps, false);
        try {
            analysis.refresh();
            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> analysis.snapshot().items().stream().allMatch(row -> row.observedAt() != null));
            var mvc = MockMvcBuilders.standaloneSetup(new StartupAnalysisController(auth, analysis)).build();
            var body = JSON.readTree(mvc.perform(get("/business-settings/startup-analysis")
                    .header("Authorization", "Bearer admin-token"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            var ids = new java.util.HashSet<String>();
            body.at("/data/items").forEach(row -> ids.add(row.required("id").asText()));
            assertEquals(Set.of("database", "redis", "zlm", "amapBasemap", "amapRouting"), ids);
        } finally {
            invokeMethod(analysis, "stop");
        }
    }
}
