package io.github.lunasaw.voglander.web.api.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.CascadeChannelService;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore.CascadeAssociation;
import io.github.lunasaw.voglander.repository.entity.CascadeChannelDO;
import io.github.lunasaw.voglander.web.api.cascade.assembler.CascadeWebAssembler;
import io.github.lunasaw.voglander.web.api.cascade.req.CascadeChannelCreateReq;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** #456. Only storage, the token lookup and the competing commit are simulated. */
class CascadeBindingSnapshotTest {
    private static final String CHANNEL = "/api/v1/cascade/channel";
    private static final String BATCH = CHANNEL + "/batchBind";
    private static final String DETAIL = CHANNEL + "/456";
    private static final String LOGIN = "Bearer binding-operator";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CascadeChannelService rows = mock(CascadeChannelService.class);
    private final DeviceRegistrationStore assets = mock(DeviceRegistrationStore.class);
    private final DataSource dataSource = mock(DataSource.class);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
    private final CascadeChannelManager manager = new CascadeChannelManager(rows, transactions);
    private final CascadeWebAssembler assembler = new CascadeWebAssembler();
    private final List<CascadeChannelDO> committed = new ArrayList<>();
    private final List<CascadeChannelDO> pending = new ArrayList<>();
    private final List<Integer> rolledBack = new ArrayList<>();
    private final List<Connection> connections = new ArrayList<>();
    private final List<CascadeChannelDO> attempts = new ArrayList<>();
    private MockMvc mvc;
    private Runnable competingCommit;
    private boolean ownershipLost;
    private boolean refuseRollback;
    private boolean refuseCommit;

    @BeforeEach
    void setup() throws SQLException {
        if (TableInfoHelper.getTableInfo(CascadeChannelDO.class) == null) {
            var metadata = new MapperBuilderAssistant(new MybatisConfiguration(), "mock");
            TableInfoHelper.initTableInfo(metadata, CascadeChannelDO.class);
        }
        var devices = new OnvifDeviceManager(null, null);
        setField(devices, "associations", assets);
        setField(manager, "onvifDevices", devices);
        var controller = new CascadeChannelController();
        setField(controller, "cascadeChannelManager", manager);
        setField(controller, "cascadeWebAssembler", assembler);
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("binding-operator")).thenReturn(new UserDTO());
        Object endpoint = proxy.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(endpoint).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();

        when(dataSource.getConnection()).thenAnswer(call -> connection());
        when(assets.cascadeAssociation(anyString(), anyString())).thenAnswer(call ->
            new CascadeAssociation(1, null, null, !ownershipLost, ownershipLost));
        when(rows.count(any())).thenAnswer(call -> matches(call.getArgument(0), true).count());
        when(rows.getOne(any())).thenAnswer(call -> matches(call.getArgument(0), false).findFirst().orElse(null));
        when(rows.getById(anyLong())).thenAnswer(call -> committed.stream()
            .filter(row -> row.getId().equals(call.getArgument(0))).findFirst().orElse(null));
        when(rows.save(any(CascadeChannelDO.class))).thenAnswer(call -> {
            CascadeChannelDO row = call.getArgument(0);
            attempts.add(row);
            if (competingCommit != null && attempts.size() == 1) {
                competingCommit.run();
                throw snapshot();
            }
            row.setId(456L + pending.size());
            row.setEnabled(1);
            row.setCreateTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(1700000000000L), ZoneId.systemDefault()));
            row.setUpdateTime(row.getCreateTime());
            pending.add(row);
            return true;
        });
    }

    private Connection connection() throws SQLException {
        assertTrue(pending.isEmpty(), "previous transaction not cleaned up");
        if (!connections.isEmpty()) verify(connections.get(connections.size() - 1)).close();
        var connection = mock(Connection.class);
        connections.add(connection);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_SERIALIZABLE);
        when(connection.getAutoCommit()).thenReturn(true);
        doAnswer(call -> {
            if (refuseCommit) throw snapshot();
            committed.addAll(pending);
            pending.clear();
            return null;
        }).when(connection).commit();
        doAnswer(call -> {
            if (refuseRollback) throw new SQLException("rollback failed");
            rolledBack.add(pending.size());
            pending.clear();
            return null;
        }).when(connection).rollback();
        return connection;
    }

    private Stream<CascadeChannelDO> matches(LambdaQueryWrapper<CascadeChannelDO> query, boolean alias) {
        String platform = parameter(query, "platform_id");
        String value = parameter(query, alias ? "cascade_channel_id" : "local_channel_id");
        return Stream.concat(committed.stream(), pending.stream()).filter(row -> platform.equals(row.getPlatformId())
            && value.equals(alias ? row.getCascadeChannelId() : row.getLocalChannelId()));
    }

    private static String parameter(LambdaQueryWrapper<?> query, String column) {
        var expression = Pattern.compile("\\b" + column + " = #\\{ew.paramNameValuePairs\\.(\\w+)").matcher(query.getSqlSegment());
        assertTrue(expression.find(), column);
        return (String) query.getParamNameValuePairs().get(expression.group(1));
    }

    private static UncategorizedSQLException snapshot() {
        return new UncategorizedSQLException("bind", null,
            new SQLiteException("write", SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT));
    }

    private static byte[] sample(String name) throws IOException {
        var base = Path.of("scripts/backend-regression/cascade-binding-456");
        if (!Files.isDirectory(base)) base = Path.of("..").resolve(base);
        return Files.readAllBytes(base.resolve(name + ".json"));
    }

    private CascadeChannelDTO binding() throws IOException {
        return assembler.toDTO(JSON.readValue(sample("add-request"), CascadeChannelCreateReq.class));
    }

    private static MockHttpServletRequestBuilder add() throws IOException {
        return post(CHANNEL).contentType(MediaType.APPLICATION_JSON).content(sample("add-request"));
    }

    private static MockHttpServletRequestBuilder batch() throws IOException {
        return post(BATCH).contentType(MediaType.APPLICATION_JSON).content(sample("batch-request"));
    }

    private void expect(MockHttpServletRequestBuilder request, String expected) throws Exception {
        boolean anonymous = "unauth".equals(expected);
        if (!anonymous) request.header("Authorization", LOGIN);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(anonymous ? 401 : 200, response.getStatus());
        assertEquals(JSON.readTree(sample(expected)), JSON.readTree(response.getContentAsByteArray()));
    }

    private CascadeChannelDO concurrent(String local, String alias) {
        CascadeChannelDO other = new CascadeChannelDO();
        other.setId(321L);
        other.setPlatformId(attempts.get(0).getPlatformId());
        other.setLocalChannelId(local);
        other.setCascadeChannelId(alias);
        committed.add(other);
        return other;
    }

    @Test
    void retriesWholeAddAfterSnapshotAndReadsOnlyOwnPlatform() throws Exception {
        competingCommit = () -> concurrent("elsewhere", attempts.get(0).getCascadeChannelId()).setPlatformId("another");
        expect(add(), "add");
        expect(get(DETAIL), "read");
        assertEquals(List.of(0), rolledBack);
        assertEquals(2, connections.size());
        assertEquals(2, committed.size());
        assertNotSame(attempts.get(0), attempts.get(1));
        verify(assets, times(2)).cascadeAssociation(anyString(), anyString());
        verify(rows, times(2)).count(any());
    }

    @Test
    void refusesNewAliasCollisionWithoutOverwritingWinner() throws Exception {
        competingCommit = () -> concurrent("winner", attempts.get(0).getCascadeChannelId());
        expect(add(), "conflict");
        expect(get(DETAIL), "missing");
        assertEquals(List.of(0, 0), rolledBack);
        assertEquals(1, attempts.size());
        assertEquals("winner", committed.get(0).getLocalChannelId());
    }

    @Test
    void rechecksOwnershipBeforeNewInsert() throws Exception {
        competingCommit = () -> ownershipLost = true;
        expect(add(), "onvif");
        expect(get(DETAIL), "missing");
        assertTrue(committed.isEmpty());
        assertEquals(List.of(0, 0), rolledBack);
        assertEquals(1, attempts.size());
    }

    @Test
    void batchRereadsConcurrentBindingAndSkipsOnlyThatRow() throws Exception {
        competingCommit = () -> concurrent(attempts.get(0).getLocalChannelId(), "existing");
        expect(batch(), "batch1");
        assertEquals(List.of(0), rolledBack);
        assertEquals(2, connections.size());
        assertEquals(2, committed.size());
        assertEquals("existing", committed.get(0).getCascadeChannelId());
        var second = committed.get(1);
        assertNotEquals(attempts.get(0).getLocalChannelId(), second.getLocalChannelId());
        assertEquals(second.getLocalChannelId(), second.getCascadeChannelId());
        verify(rows, times(3)).getOne(any());
    }

    @Test
    void secondItemCollisionRollsBackEntireRetriedBatch() throws Exception {
        String alias = JSON.readTree(sample("batch-request")).at("/channels/1/localChannelId").asText();
        competingCommit = () -> concurrent("winner", alias);
        expect(batch(), "batch-conflict");
        expect(get(DETAIL), "missing");
        assertEquals(List.of(0, 1), rolledBack);
        assertEquals(2, connections.size());
        assertEquals(1, committed.size());
        assertEquals("winner", committed.get(0).getLocalChannelId());
    }

    @Test
    void anonymousWritesDoNotRunAndOrdinaryBatchCommitsOnce() throws Exception {
        expect(add(), "unauth");
        expect(batch(), "unauth");
        assertTrue(connections.isEmpty());
        verifyNoInteractions(rows, assets);
        expect(batch(), "batch2");
        expect(get(DETAIL), "read");
        assertEquals(1, connections.size());
        assertTrue(rolledBack.isEmpty());
        assertEquals(2, committed.size());
    }

    @Test
    void snapshotRetryIsBoundedAndSecondFailureIsExposed() throws Exception {
        doThrow(snapshot(), snapshot()).when(rows).save(any(CascadeChannelDO.class));
        expect(add(), "error");
        expect(get(DETAIL), "missing");
        assertEquals(List.of(0, 0), rolledBack);
        assertEquals(2, connections.size());
        verify(rows, times(2)).save(any(CascadeChannelDO.class));
    }

    @Test
    void editIsNotReplayedAfterSnapshotConflict() throws Exception {
        expect(add(), "add");
        doThrow(snapshot()).when(rows).updateById(any(CascadeChannelDO.class));
        // The old binding does not conflict with itself during alias validation.
        doReturn(0L).when(rows).count(any());
        expect(put(DETAIL).contentType(MediaType.APPLICATION_JSON).content(sample("edit-request")), "edit-error");
        expect(get(DETAIL), "read");
        assertEquals(List.of(0), rolledBack);
        verify(rows).updateById(any(CascadeChannelDO.class));
    }

    @Test
    void ordinaryBusyAndOtherDriversAreNotRetried() throws Exception {
        for (SQLException cause : List.of(new SQLiteException("busy", SQLiteErrorCode.SQLITE_BUSY),
            new SQLiteException("recovery", SQLiteErrorCode.SQLITE_BUSY_RECOVERY),
            new SQLiteException("timeout", SQLiteErrorCode.SQLITE_BUSY_TIMEOUT),
            new SQLException("SQLITE_BUSY_SNAPSHOT", null, 517))) {
            var failure = new UncategorizedSQLException("bind", null, cause);
            doThrow(failure).when(rows).save(any(CascadeChannelDO.class));
            assertSame(failure, assertThrows(UncategorizedSQLException.class, () -> manager.add(binding())));
        }
        assertEquals(4, connections.size());
        assertEquals(List.of(0, 0, 0, 0), rolledBack);
    }

    @Test
    void joinedTransactionBelongsToCaller() throws Exception {
        var failure = snapshot();
        doThrow(failure).when(rows).save(any(CascadeChannelDO.class));
        var dto = binding();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertSame(failure, assertThrows(UncategorizedSQLException.class, () -> manager.add(dto)));
            assertTrue(status.isRollbackOnly());
            status.setRollbackOnly();
        });
        verify(rows).save(any(CascadeChannelDO.class));
        assertEquals(1, connections.size());
        assertEquals(List.of(0), rolledBack);
    }

    @Test
    void noRetryWithoutSynchronizationOrAfterInterruption() throws Exception {
        var failure = snapshot();
        doThrow(failure).when(rows).save(any(CascadeChannelDO.class));
        transactions.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
        assertSame(failure, assertThrows(UncategorizedSQLException.class, () -> manager.add(binding())));
        transactions.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_ALWAYS);
        var dto = binding();
        doAnswer(call -> {
            Thread.currentThread().interrupt();
            throw failure;
        }).when(rows).save(any(CascadeChannelDO.class));
        try {
            assertSame(failure, assertThrows(UncategorizedSQLException.class, () -> manager.add(dto)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, connections.size());
        assertEquals(List.of(0, 0), rolledBack);
    }

    @Test
    void uncertainRollbackOrLateFailureCannotReplay() throws Exception {
        refuseRollback = true;
        doThrow(snapshot()).when(rows).save(any(CascadeChannelDO.class));
        assertThrows(TransactionSystemException.class, () -> manager.add(binding()));
        assertEquals(1, connections.size());
        assertTrue(rolledBack.isEmpty());
        verify(rows).save(any(CascadeChannelDO.class));
    }

    @Test
    void failureDuringCommitIsNotAnInsertFailure() throws Exception {
        refuseCommit = true;
        transactions.setRollbackOnCommitFailure(true);
        assertThrows(UncategorizedSQLException.class, () -> manager.add(binding()));
        assertEquals(1, connections.size());
        assertEquals(List.of(1), rolledBack);
        assertTrue(committed.isEmpty());
    }

    @Test
    void afterCommitCannotRepeatACommittedInsert() throws Exception {
        var failure = snapshot();
        when(assets.cascadeAssociation(anyString(), anyString())).thenAnswer(call -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw failure;
                }
            });
            return new CascadeAssociation(1, null, null, true, false);
        });
        assertSame(failure, assertThrows(UncategorizedSQLException.class, () -> manager.add(binding())));
        assertEquals(1, connections.size());
        assertEquals(1, committed.size());
        expect(get(DETAIL), "read");
    }
}
