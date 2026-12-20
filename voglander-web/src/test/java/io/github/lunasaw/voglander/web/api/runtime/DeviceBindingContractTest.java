package io.github.lunasaw.voglander.web.api.runtime;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceRegistrationManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.service.CascadeChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.entity.CascadeChannelDO;
import io.github.lunasaw.voglander.web.api.cascade.CascadeChannelController;
import io.github.lunasaw.voglander.web.api.cascade.assembler.CascadeWebAssembler;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class DeviceBindingContractTest {
    private static final String STAMP = "1700000000000";
    private final DeviceRegistrationStore assets = mock(DeviceRegistrationStore.class);

    @Test
    void registeredAssetIsRejectedBeforeWriting() throws Exception {
        var registrations = BeanUtils.instantiateClass(DeviceRegistrationManager.class
            .getDeclaredConstructor(DeviceRegistrationStore.class, DeviceService.class), assets, mock(DeviceService.class));
        var devices = mock(DeviceManager.class);
        var controller = new DeviceController();
        setField(controller, "deviceWebAssembler", new DeviceWebAssembler());
        setField(controller, "registrations", registrations);
        setField(controller, "deviceManager", devices);
        var http = StateContract.business(controller);
        http.bind("qaStamp", STAMP);
        var ids = List.of(http.requestData("device-13").required("deviceId").textValue());
        when(assets.hasRegistration(ids)).thenReturn(true);
        var refusal = http.call("device-13");
        assertFalse(refusal.required("msg").textValue().isBlank());
        verify(assets).hasRegistration(ids);
        verifyNoMoreInteractions(assets);
        verifyNoInteractions(devices);
        http.order("device", 13);
    }

    @Test
    void bindEditSkipDuplicateAndRemoveOnlyThisBinding() throws Exception {
        if (TableInfoHelper.getTableInfo(CascadeChannelDO.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"),
                CascadeChannelDO.class);
        }
        var db = mock(DataSource.class);
        when(db.getConnection()).thenAnswer(i -> mock(Connection.class));
        var rows = mock(CascadeChannelService.class);
        var bindings = new CascadeChannelManager(rows, new DataSourceTransactionManager(db));
        var devices = new OnvifDeviceManager(null, null);
        setField(devices, "associations", assets);
        setField(bindings, "onvifDevices", devices);
        var controller = new CascadeChannelController();
        setField(controller, "cascadeChannelManager", bindings);
        setField(controller, "cascadeWebAssembler", new CascadeWebAssembler());
        var http = StateContract.business(controller);
        http.bind("qaStamp", STAMP);
        var create = http.requestData("cascade-6");
        when(assets.cascadeAssociation(create.get("localDeviceId").textValue(), create.get("localChannelId").textValue()))
            .thenReturn(new DeviceRegistrationStore.CascadeAssociation(1, null, null, true, false));

        var table = new HashMap<Long, CascadeChannelDO>();
        var other = new CascadeChannelDO();
        other.setId(3L);
        other.setPlatformId("other");
        table.put(3L, other);
        when(rows.save(any(CascadeChannelDO.class))).thenAnswer(call -> {
            CascadeChannelDO added = call.getArgument(0);
            added.setId(4L);
            return table.putIfAbsent(4L, added) == null;
        });
        when(rows.getById(anyLong())).thenAnswer(call -> table.get(call.<Long>getArgument(0)));
        when(rows.getOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<CascadeChannelDO> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("platform_id = ") && sql.contains("local_channel_id = "));
            var params = query.getParamNameValuePairs().values();
            return table.values().stream().filter(row -> params.contains(row.getPlatformId())
                && params.contains(row.getLocalChannelId())).findFirst().orElse(null);
        });
        when(rows.updateById(any(CascadeChannelDO.class))).thenAnswer(call -> {
            CascadeChannelDO update = call.getArgument(0);
            var row = table.get(update.getId());
            if (row == null) return false;
            row.setCascadeName(update.getCascadeName());
            row.setCascadeChannelId(update.getCascadeChannelId());
            return true;
        });
        when(rows.removeById(anyLong())).thenAnswer(call -> table.remove(call.<Long>getArgument(0)) != null);

        var id = http.call("cascade-6").required("data");
        assertEquals(4L, id.asLong());
        http.bind("bindKey", id.asText());
        assertEquals(2, table.size());
        checkBinding(http.call("cascade-7"), create);
        assertTrue(http.call("cascade-8").required("data").booleanValue());
        var changed = http.call("cascade-7");
        checkBinding(changed, http.requestData("cascade-8"));
        var duplicate = http.call("cascade-9").required("data");
        assertTrue(duplicate.isIntegralNumber());
        assertEquals(0, duplicate.intValue());
        assertEquals(changed, http.call("cascade-7"));
        verify(rows, times(1)).save(any(CascadeChannelDO.class));
        verify(rows, times(1)).updateById(any(CascadeChannelDO.class));
        assertTrue(http.call("cascade-12").required("data").booleanValue());
        assertEquals(Map.of(3L, other), table);
        http.order("cascade", 6, 7, 8, 7, 9, 7, 12);
    }

    private static void checkBinding(JsonNode response, JsonNode expected) {
        var actual = response.required("data");
        assertEquals(4L, actual.required("id").asLong());
        expected.fields().forEachRemaining(e -> assertEquals(e.getValue(), actual.required(e.getKey()), e.getKey()));
    }
}
