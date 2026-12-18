package io.github.lunasaw.voglander.web.api.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.beans.PropertyDescriptor;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.luna.common.text.CharsetUtil;

import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;
import io.github.lunasaw.voglander.web.api.device.req.DeviceEntityReq;

class DeviceEntityReqTest {

    @Test
    void exposesOnlyTheOriginalThirteenNullableProperties() {
        var request = new DeviceEntityReq();
        var properties = writable(DeviceEntityReq.class);
        assertEquals(13, properties.size());
        assertEquals(writable(DeviceDO.class), properties);
        assertEquals(new DeviceDTO(), DeviceWebAssembler.toExactQuery(request).getEntity());
    }

    private Map<String, Class<?>> writable(Class<?> type) {
        return Arrays.stream(BeanUtils.getPropertyDescriptors(type))
            .filter(property -> property.getWriteMethod() != null)
            .collect(Collectors.toMap(PropertyDescriptor::getName, PropertyDescriptor::getPropertyType));
    }

    @Test
    void lookupParsesExtensionsAndAppliesTheOriginalDefaults() {
        var request = new DeviceEntityReq();
        var extension = new DeviceDTO.ExtendInfo();
        extension.setSerialNumber("device-query");
        request.setExtend(JSON.toJSONString(extension));

        var lookup = DeviceWebAssembler.toLookupQuery(request);
        assertEquals(request.getExtend(), lookup.getExtend());
        assertEquals("device-query", lookup.getExtendInfo().getSerialNumber());
        assertEquals(CharsetUtil.UTF_8, lookup.getExtendInfo().getCharset());
        assertEquals(StreamModeEnum.UDP.getType(), lookup.getExtendInfo().getStreamMode());

        extension.setCharset("GBK");
        extension.setStreamMode("TCP");
        request.setExtend(JSON.toJSONString(extension));
        assertEquals(extension, DeviceWebAssembler.toLookupQuery(request).getExtendInfo());
        assertEquals(request.getExtend(), DeviceWebAssembler.toExactQuery(request).getEntity().getExtend());
    }

    @Test
    void exactFiltersKeepRawValuesEvenWhenLookupRejectsTheExtension() {
        var request = new DeviceEntityReq();
        var time = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123456789);
        request.setKeepaliveTime(time);
        request.setStatus(0);
        request.setName("");
        request.setExtend("invalid-extension");
        assertThrows(JSONException.class, () -> DeviceWebAssembler.toLookupQuery(request));

        var exact = DeviceWebAssembler.toExactQuery(request).getEntity();
        assertEquals(time, exact.getKeepaliveTime());
        assertEquals(0, exact.getStatus());
        assertEquals("", exact.getName());
        assertEquals("invalid-extension", exact.getExtend());
        assertNull(exact.getExtendInfo());
    }
}
