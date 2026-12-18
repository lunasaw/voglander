package io.github.lunasaw.voglander.web.api.onvif;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.manager.domaon.dto.LoginDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OnvifPtzTest {
    private static final String URL = "/api/v1/onvif/devices/camera/ptz/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MAIN = "\"profile\":\"main\"";
    private static final String AUTH = MAIN + ",\"credentials\":{\"username\":\"ptz-lab\",\"password\":\"test-only-ptz-password\"}";
    private static final String MOVE_ABSOLUTE = AUTH + ",\"mode\":\"absolute\",\"pan\":0.25,\"tilt\":0.1,\"zoom\":0.3";

    @Test
    void absentPtzDoesNotClaimSuccessAndInvalidRequestsDoNotReachDevice() throws Exception {
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        fixture.createContext("/device", x -> {
            try (x) {
                requests.incrementAndGet();
                x.getRequestBody().readAllBytes();
                byte[] reply = """
                    <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                xmlns:t="http://www.onvif.org/ver10/device/wsdl">
                      <s:Body><t:GetServicesResponse/></s:Body>
                    </s:Envelope>
                    """.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, reply.length);
                x.getResponseBody().write(reply);
            }
        });
        fixture.start();
        try {
            var app = app("http://127.0.0.1:" + fixture.getAddress().getPort() + "/device");
            app.perform(post(URL + "status").servletPath(URL + "status").param("token", "operator")
                .contentType(MediaType.APPLICATION_JSON).content("{" + MAIN + "}")).andExpect(status().isUnauthorized());
            app.perform(post(URL + "status").servletPath(URL + "status").header("Authorization", "Bearer viewer")
                .contentType(MediaType.APPLICATION_JSON).content("{" + MAIN + "}")).andExpect(status().isForbidden());
            call(app, "status", "\"profile\":\"@zlm-default\"").andExpect(status().isBadRequest());
            call(app, "move", MAIN + ",\"mode\":\"continuous\",\"pan\":2,\"tilt\":0,\"zoom\":0")
                .andExpect(status().isBadRequest());
            assertEquals(0, requests.get());
            call(app, "status", MAIN).andExpect(status().isNotImplemented()).andExpect(jsonPath("$.code").value(501));
            assertEquals(1, requests.get());
        } finally {
            fixture.stop(0);
        }
    }

    /**
     * Real wire contract using a separate JVM and the 0.1.0 Maven Central simulator JAR.
     * Run with -Donvif.ptz.simulator.jar=/absolute/path/onvif-server-0.1.0.jar.
     */
    @Test
    @EnabledIfSystemProperty(named = "onvif.ptz.simulator.jar", matches = ".+")
    void productControllerMovesAndStopsCameraAndPersistsPresetsOnIndependentSimulator() throws Exception {
        Path jar = Path.of(System.getProperty("onvif.ptz.simulator.jar")).toAbsolutePath();
        assertTrue(Files.isRegularFile(jar), "Expected official simulator JAR");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-jar", jar.toString(), "--bind", "127.0.0.1", "--main-rtsp", "rtsp://127.0.0.1:8554/main",
            "--sub-rtsp", "rtsp://127.0.0.1:8554/sub", "--username", "ptz-lab").redirectErrorStream(true);
        builder.environment().put("ONVIF_LAB_PASSWORD", "test-only-ptz-password");
        // JVM proxy configuration must not leak into isolated simulator runs or cover the ready event.
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = builder.start();
        try (var lines = process.inputReader(StandardCharsets.UTF_8)) {
            String endpoint = null;
            for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                endpoint == null && process.isAlive() && System.nanoTime() < deadline;) {
                if (!lines.ready()) {
                    Thread.sleep(25);
                    continue;
                }
                String line = lines.readLine();
                if (line != null && line.contains("\"event\":\"ready\"")) endpoint = JSON.readTree(line).path("endpoint").asText();
            }
            assertNotNull(endpoint, "Independent simulator did not report an HTTP address");
            var app = app(endpoint);
            call(app, "status", MAIN).andExpect(status().isUnprocessableEntity());
            call(app, "status", AUTH).andExpect(status().isOk());
            call(app, "move", MOVE_ABSOLUTE).andExpect(status().isOk());
            call(app, "move", AUTH + ",\"mode\":\"relative\",\"pan\":0.15,\"tilt\":-0.1,\"zoom\":0.1")
                .andExpect(status().isOk());
            assertEquals(.40, position(app), .001);

            var added = call(app, "presets/set", AUTH + ",\"name\":\"Gate & corner\"").andExpect(status().isOk()).andReturn();
            String token = JSON.readTree(added.getResponse().getContentAsByteArray()).path("data").path("token").asText();
            assertFalse(token.isBlank());
            String preset = AUTH + ",\"preset\":" + JSON.writeValueAsString(token);
            call(app, "presets", AUTH).andExpect(jsonPath("$.data[0].name").value("Gate & corner"));
            call(app, "move", MOVE_ABSOLUTE).andExpect(status().isOk());
            call(app, "presets/goto", preset).andExpect(status().isOk());
            assertEquals(.40, position(app), .001);
            call(app, "move", MOVE_ABSOLUTE).andExpect(status().isOk());
            call(app, "presets/set", preset + ",\"name\":\"Gate updated\"").andExpect(status().isOk());
            call(app, "presets", AUTH).andExpect(jsonPath("$.data[0].position.pan").value(.25));
            call(app, "presets/remove", preset).andExpect(status().isOk());
            call(app, "presets", AUTH).andExpect(jsonPath("$.data").isEmpty());
            call(app, "presets/goto", preset).andExpect(status().isBadGateway());

            call(app, "move", AUTH + ",\"mode\":\"continuous\",\"pan\":0.5,\"tilt\":0,\"zoom\":0").andExpect(status().isOk());
            call(app, "status", AUTH).andExpect(jsonPath("$.data.panTiltState").value("MOVING"));
            Thread.sleep(140);
            call(app, "stop", AUTH).andExpect(status().isOk());
            var stopped = call(app, "status", AUTH).andExpect(jsonPath("$.data.panTiltState").value("IDLE")).andReturn();
            double end = JSON.readTree(stopped.getResponse().getContentAsByteArray()).path("data").path("position").path("pan").asDouble();
            assertTrue(end > .25, "Camera moved before stop");
            Thread.sleep(130);
            assertEquals(end, position(app), .001);
        } finally {
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        }
    }

    private static MockMvc app(String address) {
        var registry = new OnvifRegistry(mock(OnvifDeviceManager.class)) {
            @Override Camera get(String id) {
                if (!"camera".equals(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                return new Camera(id, "Synthetic camera", "lab", address);
            }
        };
        AuthService auth = new AuthService() {
            @Override public UserDTO getUserByToken(String token) {
                if (!"operator".equals(token) && !"viewer".equals(token)) return null;
                var user = new UserDTO();
                user.setId("operator".equals(token) ? 1L : 2L);
                user.setPermissions("operator".equals(token) ? List.of("Media:Onvif:List", "Media:Onvif:Operate") : List.of("Media:Onvif:List"));
                return user;
            }
            @Override public String login(LoginDTO login) { throw new UnsupportedOperationException(); }
            @Override public void logout(String token) { throw new UnsupportedOperationException(); }
            @Override public String refreshToken(String token) { throw new UnsupportedOperationException(); }
            @Override public List<String> getUserPermissions(Long id) { throw new UnsupportedOperationException(); }
        };
        return MockMvcBuilders.standaloneSetup(new OnvifPtzController(registry, new OnvifPtz(new OnvifNetwork("127.0.0.1/32"))))
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    private static ResultActions call(MockMvc app, String operation, String body) throws Exception {
        return app.perform(post(URL + operation).servletPath(URL + operation).header("Authorization", "Bearer operator")
            .contentType(MediaType.APPLICATION_JSON).content("{" + body + "}"));
    }

    private static double position(MockMvc app) throws Exception {
        var response = call(app, "status", AUTH).andExpect(status().isOk()).andReturn().getResponse();
        return JSON.readTree(response.getContentAsByteArray()).path("data").path("position").path("pan").asDouble();
    }
}
