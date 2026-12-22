package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.server.ResponseStatusException;

class OnvifRegistrationFailureTest {
    static final String PATH = "/api/v1/onvif/devices";
    static final String A = "http://192.0.2.1:8080/onvif/device_service";
    static final String B = "https://192.0.2.2/onvif/device_service";
    static final String DUPLICATE = "该媒体节点已添加此设备";
    static final String FAILURE = "无法完成 ONVIF 操作";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path directory;
    JdbcTemplate db;
    OnvifEnrollment enrollment;
    MockMvc mvc;

    @BeforeEach
    void prepare() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("registry.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql")).execute(source);
        db = new JdbcTemplate(source);
        open(OnvifRegistryTestFixture.registry(db));
    }

    void open(OnvifRegistry registry) {
        var network = new OnvifNetwork("192.0.2.0/24");
        var nodes = mock(MediaNodeManager.class);
        var node = new MediaNodeDTO();
        node.setEnabled(true);
        when(nodes.getDTOByServerId("node-a")).thenReturn(node);
        when(nodes.getDTOByServerId("node-b")).thenReturn(node);
        var media = new OnvifMedia(nodes, network, false);
        enrollment = new OnvifEnrollment(network, media, null, registry, "");
        mvc = app(new OnvifController(network, registry, media, null, null, enrollment));
    }

    private MockMvc app(OnvifController controller) {
        var auth = mock(AuthService.class);
        var read = new UserDTO();
        read.setId(20L);
        read.setPermissions(List.of("Media:Onvif:List"));
        var write = new UserDTO();
        write.setId(21L);
        write.setPermissions(List.of("Media:Onvif:List", "Media:Onvif:Operate"));
        when(auth.getUserByToken("read")).thenReturn(read);
        when(auth.getUserByToken("write")).thenReturn(write);
        return MockMvcBuilders.standaloneSetup(controller)
            .addInterceptors(new JwtAuthInterceptor(auth)).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void close() {
        if (enrollment != null) enrollment.close();
    }

    JsonNode request(String id, String name, String node, String address, String actor, int status, String message)
            throws Exception {
        var request = id == null ? post(PATH) : put(PATH + "/{id}", id);
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        request.with(r -> { r.setServletPath(r.getRequestURI()); return r; });
        var input = new OnvifController.Target(name, node, address);
        var response = mvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsBytes(input))).andReturn().getResponse();
        var body = response.getContentAsString(StandardCharsets.UTF_8);
        var parsed = JSON.readTree(body);
        System.out.println("HTTP|" + (id == null ? "POST" : "PUT") + "|" + response.getStatus() + "|" + body);
        assertEquals(status, response.getStatus());
        assertEquals(status == 200 ? 0 : status, parsed.path("code").intValue());
        assertTrue(parsed.path("code").isIntegralNumber());
        assertEquals(message, parsed.path("msg").asText());
        assertEquals(status == 200, parsed.has("data"));
        assertFalse(body.contains("fixture_internal") || body.contains("tb_device") || body.contains("tb_onvif"));
        if (id != null && status == 403) {
            var expected = SharedApifox.response("page:MediaOnvif:reject", "PUT", PATH + "/{id}");
            assertEquals(expected.status(), response.getStatus());
            assertEquals(JSON.readTree(expected.body()), parsed);
        }
        return parsed.path("data");
    }

    List<?> snapshot() {
        return List.of(db.queryForList("SELECT * FROM tb_device ORDER BY id"),
            db.queryForList("SELECT * FROM tb_onvif_device ORDER BY id"));
    }

    String create() throws Exception {
        String id = request(null, " Camera ", "node-a", A, "write", 200, "操作成功").get("id").asText();
        assertEquals(id, UUID.fromString(id).toString());
        assertLinked(id, "Camera", "node-a", A, 8080);
        return id;
    }

    void assertLinked(String id, String label, String node, String address, int port) throws Exception {
        var row = db.queryForMap("""
            SELECT d.device_id,d.name,d.server_ip,d.type,d.port,d.extend,r.id,r.label,r.server_id,r.endpoint
            FROM tb_onvif_device r JOIN tb_device d ON d.device_id=? WHERE r.id=?
            """, "onvif-" + id, id);
        assertEquals(id, row.get("id"));
        assertEquals("onvif-" + id, row.get("device_id"));
        assertEquals(3, ((Number) row.get("type")).intValue());
        assertEquals(port, ((Number) row.get("port")).intValue());
        assertEquals(label, row.get("name"));
        assertEquals(label, row.get("label"));
        assertEquals(node, row.get("server_id"));
        assertEquals(node, row.get("server_ip"));
        assertEquals(address, row.get("endpoint"));
        var metadata = JSON.readTree(row.get("extend").toString()).get("onvif");
        assertEquals(node, metadata.get("mediaNodeId").asText());
        assertEquals(address, metadata.get("serviceAddress").asText());
    }

    @Test
    void postAndPutRequireBothPermissionsAndPreserveRejections() throws Exception {
        String id = create();
        var initial = snapshot();
        for (String target : new String[]{null, id}) {
            request(target, "X", "node-b", B, null, 401, "未登录或 token 已过期");
            request(target, "X", "node-b", B, "read", 403, "无权限执行此操作");
            request(target, "  ", "node-b", B, "write", 400, "设备名称需在 1 到 80 字符之间");
            request(target, "X", "missing", B, "write", 404, "媒体节点不存在或未启用");
            request(target, "X", "node-b", "http://198.51.100.20/onvif/device_service", "write", 400,
                "设备地址不在允许网段，或设备返回了不安全的服务地址");
        }
        request("missing", "X", "node-b", B, "write", 404, "ONVIF 设备不存在");
        assertEquals(initial, snapshot());
    }

    @Test
    void sharedNetworkFailureRejectsInformationAndLabPreviewBeforeSoap() throws Exception {
        var store = mock(OnvifNetworkSettingsStore.class);
        when(store.read()).thenThrow(new DataRetrievalFailureException("private storage failure"));
        var network = new OnvifNetwork(new OnvifNetworkSettings(new OnvifNetworkSettingsManager(store), "", false));
        var registry = mock(OnvifRegistry.class);
        when(registry.get("camera")).thenReturn(new OnvifRegistry.Camera("camera", "Camera", "node-a", A));
        var soap = mock(OnvifSoap.class);
        var lab = new OnvifLab(network, soap, null, null, null, null, null, "node-a", "", "", "");
        // Model an already running simulator owned by the authenticated writer, without creating a process.
        var process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);
        ReflectionTestUtils.setField(lab, "process", process);
        ReflectionTestUtils.setField(lab, "owner", "21");
        ReflectionTestUtils.setField(lab, "endpoint", A);
        var client = app(new OnvifController(network, registry, null, soap, lab, null));
        try {
            assertNetworkFailure(client, "page:MediaOnvif:bad", PATH + "/{id}/information", "camera");
            assertNetworkFailure(client, "page:ProtocolLabOnvif:fail", "/api/v1/onvif/lab/server/preview/{lane}", "main");
            verify(store, times(2)).read();
            verifyNoInteractions(soap);
        } finally {
            lab.shutdown();
        }
    }

    private void assertNetworkFailure(MockMvc client, String binding, String route, String value) throws Exception {
        var expected = SharedApifox.response(binding, "POST", route);
        assertEquals(503, expected.status());
        var response = client.perform(post(route, value).header("Authorization", "Bearer write")
            .with(req -> { req.setServletPath(req.getRequestURI()); return req; })
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse();
        assertEquals(expected.status(), response.getStatus());
        assertEquals(JSON.readTree(expected.body()), JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
    }

    @Test
    void realDuplicateIsScopedToNodeAndEditingPreservesDeviceIdentity() throws Exception {
        String id = create();
        String other = request(null, "Other", "node-b", A, "write", 200, "操作成功").get("id").asText();
        assertNotEquals(id, other);
        var initial = snapshot();
        request(null, "X", "node-a", A, "write", 409, DUPLICATE);
        request(id, "X", "node-b", A, "write", 409, DUPLICATE);
        assertEquals(initial, snapshot());
        assertEquals(id, request(id, " Renamed ", "node-a", A, "write", 200, "操作成功").get("id").asText());
        assertEquals(id, request(id, " Moved ", "node-b", B, "write", 200, "操作成功").get("id").asText());
        assertLinked(id, "Moved", "node-b", B, 443);
        assertLinked(other, "Other", "node-b", A, 8080);
        db.update("DELETE FROM tb_device WHERE device_id=?", "onvif-" + id);
        var orphan = snapshot();
        request(id, "X", "node-a", A, "write", 409, "设备资产关联不存在，请检查数据");
        assertEquals(orphan, snapshot());
    }

    void constraint(String id, String label) throws Exception {
        var before = snapshot();
        request(id, label, "node-b", B, "write", 500, FAILURE);
        assertEquals(before, snapshot());
    }

    @Test
    void firstAndSecondWriteConstraintFailuresDoNotLeavePartialRows() throws Exception {
        String id = create();
        for (String table : List.of("tb_device", "tb_onvif_device")) {
            for (String operation : List.of("INSERT", "UPDATE")) {
                db.execute("CREATE TRIGGER fail_write BEFORE " + operation + " ON " + table
                    + " BEGIN SELECT RAISE(ABORT,'fixture_internal'); END");
                constraint(operation.equals("INSERT") ? null : id, "Rejected");
                db.execute("DROP TRIGGER fail_write");
            }
        }
    }

    @Test
    void unrelatedUniqueIndexOnTheRegistrationMustNotBeTreatedAsTheEndpointKey() throws Exception {
        create();
        String other = request(null, "Other", "node-b", A, "write", 200, "操作成功").get("id").asText();
        db.execute("CREATE UNIQUE INDEX fixture_internal ON tb_onvif_device(label)");
        constraint(null, "Camera");
        constraint(other, "Camera");
    }

    private Object transactional(Object target) {
        var tx = new TransactionInterceptor();
        tx.setTransactionManager(new DataSourceTransactionManager(db.getDataSource()));
        tx.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(tx);
        return proxy.getProxy();
    }

    private OnvifRegistry staleLookup(JdbcTemplate jdbc) {
        // Only the precheck misses. Both writes and the post-failure evidence query use the real database.
        var store = new OnvifDeviceStore(jdbc) {
            @Override public RegistrationRow find(String node, String endpoint) { return null; }
        };
        var manager = new OnvifDeviceManager(store, mock(DeviceManager.class));
        return new OnvifRegistry((OnvifDeviceManager) transactional(manager));
    }

    @Test
    void databaseConflictRequiresAnotherHolderOfTheExactNodeAndEndpoint() throws Exception {
        String id = create();
        String other = request(null, "Other", "node-b", A, "write", 200, "操作成功").get("id").asText();
        db.execute("CREATE UNIQUE INDEX fixture_internal ON tb_onvif_device(label)");
        close();
        open(staleLookup(db));
        var before = snapshot();
        request(null, "Third", "node-a", A, "write", 409, DUPLICATE);
        request(other, "Changed", "node-a", A, "write", 409, DUPLICATE);
        request(null, "Other", "node-a", A, "write", 409, DUPLICATE);
        request(id, "Other", "node-a", A, "write", 500, FAILURE);
        request(id, "Other", "node-b", B, "write", 500, FAILURE);
        assertEquals(before, snapshot());
    }

    @Test
    void failedEvidenceReadPreservesBothCausesAndRollsBackTheAsset() throws Exception {
        create();
        var before = snapshot();
        var unavailable = new DataRetrievalFailureException("fixture_internal");
        var registry = staleLookup(new JdbcTemplate(db.getDataSource()) {
            @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                throw unavailable;
            }
        });
        var error = assertThrows(ResponseStatusException.class, () -> registry.save(null, "Other", "node-a", A));
        assertInstanceOf(org.springframework.dao.DataAccessException.class, error.getCause());
        assertArrayEquals(new Throwable[]{unavailable}, error.getCause().getSuppressed());
        close();
        open(registry);
        request(null, "Other", "node-a", A, "write", 500, FAILURE);
        assertEquals(before, snapshot());
    }

    @Test
    void backgroundEnrollmentKeepsTheOriginalRejectionAndCanContinue() throws Exception {
        var before = snapshot();
        db.execute("CREATE TRIGGER fail_write BEFORE INSERT ON tb_onvif_device BEGIN SELECT RAISE(ABORT,'fixture_internal'); END");
        var rejected = assertThrows(ResponseStatusException.class, () -> enrollment.save(null, "Camera", "node-a", A));
        assertEquals(409, rejected.getStatusCode().value());
        assertEquals(DUPLICATE, rejected.getReason());
        assertEquals(before, snapshot());
        db.execute("DROP TRIGGER fail_write");
        assertNotNull(enrollment.save(null, "Next", "node-b", B).id());
    }

    @Test
    void credentialConfirmationKeepsItsOriginalConstraintResponse() throws Exception {
        var registry = OnvifRegistryTestFixture.registry(db);
        var media = mock(OnvifMedia.class);
        var book = mock(OnvifCredentialBook.class);
        var soap = mock(OnvifSoap.class);
        var controller = new OnvifCredentialDiscovery(book, media, new OnvifNetwork("192.0.2.0/24"),
            registry, enrollment, soap);
        var confirmation = MockMvcBuilders.standaloneSetup(transactional(controller)).build();
        when(media.discover("node-a")).thenReturn(List.of(new OnvifMedia.Discovery("Camera", A, "fixture")));
        var endpoint = URI.create(A);
        var credentials = new OnvifSoap.Credentials("fixture", UUID.randomUUID().toString());
        when(book.credentials("rule", "node-a", endpoint, "vendor")).thenReturn(credentials);
        when(soap.inspect(endpoint, credentials)).thenReturn(new OnvifSoap.Information("Vendor", "", "", "serial", List.of()));
        controller.scan("1", "node-a");
        db.execute("CREATE TRIGGER fail_write BEFORE INSERT ON tb_onvif_device BEGIN SELECT RAISE(ABORT,'fixture_internal'); END");
        var input = new OnvifCredentialDiscovery.Approval("node-a", A, "Camera", "Vendor", "rule");
        var before = snapshot();
        var response = confirmation.perform(post("/api/v1/onvif/credential-discovery/confirm")
            .requestAttr("onvifActor", "1").contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(input)))
            .andReturn().getResponse();
        var body = JSON.readTree(response.getContentAsByteArray());
        assertEquals(409, response.getStatus());
        assertEquals(409, body.path("code").intValue());
        assertEquals(DUPLICATE, body.path("msg").asText());
        assertEquals(before, snapshot());
        verify(book, never()).trust(any(), any());
    }

    @Test
    void unknownDatabaseErrorUsesSanitizedResponseAndRollsBack() throws Exception {
        String id = create();
        db.execute("CREATE TRIGGER fail_write BEFORE UPDATE ON tb_device BEGIN DELETE FROM fixture_internal; END");
        var before = snapshot();
        request(id, "X", "node-b", B, "write", 500, FAILURE);
        assertEquals(before, snapshot());
    }
}
