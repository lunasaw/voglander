package io.github.lunasaw.voglander.web.api.monitoring;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService;
import io.github.lunasaw.voglander.manager.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class MonitoringControllerTest {
    @Mock
    private AuthService auth;
    @Mock
    private MonitoringMetricService monitoring;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new MonitoringController(auth, monitoring)).build();
    }

    @Test
    void requiresAuthenticationAndPermission() throws Exception {
        when(auth.getUserByToken("missing")).thenReturn(null);
        mvc.perform(get("/api/v1/monitoring/dashboard").header("Authorization", "Bearer missing"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value(401));

        UserDTO viewer = new UserDTO();
        viewer.setPermissions(List.of("Device:List"));
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        mvc.perform(get("/api/v1/monitoring/dashboard").header("Authorization", "Bearer viewer"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void dashboardPassesFixedQueryAndDisablesCaching() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setPermissions(List.of(MonitoringController.REQUIRED_PERMISSION));
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        MonitoringMetricService.DashboardView dashboard = new MonitoringMetricService.DashboardView(
            "1", 1_700_000_000_000L,
            new MonitoringMetricService.Freshness(io.github.lunasaw.voglander.common.monitoring.MonitoringState.FRESH,
                1_700_000_000_000L, 500L),
            List.of(), List.of(), List.of());
        when(monitoring.dashboard(any())).thenReturn(dashboard);

        mvc.perform(get("/api/v1/monitoring/dashboard")
                .header("Authorization", "Bearer viewer")
                .param("range", "15m")
                .param("scope", "SYSTEM"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.schemaVersion").value("1"))
            .andExpect(jsonPath("$.data.freshness.state").value("FRESH"));
    }

    @Test
    void rejectsInvalidRangeAndPageAndUnknownMetric() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setPermissions(List.of(MonitoringController.REQUIRED_PERMISSION));
        when(auth.getUserByToken("viewer")).thenReturn(viewer);

        mvc.perform(get("/api/v1/monitoring/dashboard")
                .header("Authorization", "Bearer viewer")
                .param("range", "2d"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value(400))
            .andExpect(jsonPath("$.data.errors[0].field").value("range"))
            .andExpect(jsonPath("$.data.errors[0].reason").value("时间范围参数无效"));
        mvc.perform(get("/api/v1/monitoring/metrics/device.online_rate/snapshots")
                .header("Authorization", "Bearer viewer")
                .param("page", "0"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/monitoring/metrics/unknown.metric/snapshots")
                .header("Authorization", "Bearer viewer"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void mapsAggregateFailureToServiceUnavailable() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setPermissions(List.of(MonitoringController.REQUIRED_PERMISSION));
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        when(monitoring.dashboard(any())).thenThrow(new IllegalStateException("source down"));

        mvc.perform(get("/api/v1/monitoring/dashboard")
                .header("Authorization", "Bearer viewer")
                .param("range", "15m"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value(503));
    }
}
