package io.github.lunasaw.voglander.web.api.monitoring;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.monitoring.MonitoringService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MonitoringControllerTest {
    private AuthService auth;
    private MonitoringService monitoring;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        auth = mock(AuthService.class);
        monitoring = mock(MonitoringService.class);
        mvc = MockMvcBuilders.standaloneSetup(new MonitoringController(auth, monitoring)).build();
    }

    @Test
    void dashboardRequiresBearerAndMonitoringPermission() throws Exception {
        mvc.perform(get("/api/v1/monitoring/dashboard")).andExpect(status().isUnauthorized());

        UserDTO user = user(7L, List.of("Device:List"));
        when(auth.getUserByToken("viewer")).thenReturn(user);
        when(auth.hasActiveRolePermission(7L, "Monitoring:View")).thenReturn(false);
        mvc.perform(get("/api/v1/monitoring/dashboard").header("Authorization", "Bearer viewer"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void dashboardPassesFrozenQueryAndReturnsNoStore() throws Exception {
        UserDTO user = user(7L, List.of("Monitoring:View"));
        when(auth.getUserByToken("viewer")).thenReturn(user);
        MonitoringService.Dashboard response = new MonitoringService.Dashboard("1", 1700000000000L,
            new MonitoringService.Freshness("FRESH", 1700000000000L, 100L), List.of(), List.of(), List.of());
        when(monitoring.dashboard(any())).thenReturn(response);

        mvc.perform(get("/api/v1/monitoring/dashboard")
                .header("Authorization", "Bearer viewer")
                .param("range", "1h")
                .param("scope", "SYSTEM")
                .param("metricKeys", "device.online_rate"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.schemaVersion").value("1"));
        ArgumentCaptor<MonitoringService.Query> query = ArgumentCaptor.forClass(MonitoringService.Query.class);
        org.mockito.Mockito.verify(monitoring).dashboard(query.capture());
        org.junit.jupiter.api.Assertions.assertEquals("SYSTEM", query.getValue().scope());
        org.junit.jupiter.api.Assertions.assertEquals(List.of("device.online_rate"), query.getValue().metricKeys());
        org.junit.jupiter.api.Assertions.assertTrue(query.getValue().to() > query.getValue().from());
    }

    @Test
    void invalidRangeAndUnknownMetricAreRejectedBeforeServiceCall() throws Exception {
        UserDTO user = user(7L, List.of("Monitoring:View"));
        when(auth.getUserByToken("viewer")).thenReturn(user);
        mvc.perform(get("/api/v1/monitoring/dashboard").header("Authorization", "Bearer viewer").param("range", "2h"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mvc.perform(get("/api/v1/monitoring/dashboard").header("Authorization", "Bearer viewer").param("metricKeys", "unknown.metric"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void snapshotsValidatePaginationAndExposeMetricRows() throws Exception {
        UserDTO user = user(7L, List.of("Monitoring:View"));
        when(auth.getUserByToken("viewer")).thenReturn(user);
        MonitoringService.SnapshotPage page = new MonitoringService.SnapshotPage(
            new MonitoringService.MetricInfo("device.online_rate", "设备在线率", "PERCENT", "%"), List.of(), 1, 20, 0, 1700000000000L,
            new MonitoringService.Freshness("UNKNOWN", null, null));
        when(monitoring.snapshots(any())).thenReturn(page);
        mvc.perform(get("/api/v1/monitoring/metrics/device.online_rate/snapshots")
                .header("Authorization", "Bearer viewer").param("range", "24h").param("size", "20"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.metric.metricKey").value("device.online_rate"));
        mvc.perform(get("/api/v1/monitoring/metrics/device.online_rate/snapshots")
                .header("Authorization", "Bearer viewer").param("page", "0"))
            .andExpect(status().isBadRequest());
    }

    private static UserDTO user(long id, List<String> permissions) {
        UserDTO user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        user.setPermissions(permissions);
        return user;
    }
}
