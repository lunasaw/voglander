package io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import javax.sip.RequestEvent;
import javax.sip.header.ToHeader;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;

/**
 * VoglanderClientDeviceSupplier.checkDevice 单元测试。
 * 设备端 UA 判定入站请求是否归己处理：仅认寻址到设备本身（To 头 userId == 本端 clientId）或已授权级联 INVITE。
 *
 * @author luna
 */
@ExtendWith(MockitoExtension.class)
class VoglanderClientDeviceSupplierCheckDeviceTest {

    private static final String              CLIENT_ID  = "34020000001320000000";
    private static final String              HOST       = "127.0.0.1";

    private static final AddressFactoryImpl  ADDR_FAC   = new AddressFactoryImpl();
    private static final HeaderFactoryImpl   HEADER_FAC = new HeaderFactoryImpl();

    @Mock
    private DeviceManager                    deviceManager;
    @Mock
    private VoglanderSipClientProperties     clientProperties;

    @Mock
    private RequestEvent                     requestEvent;

    @InjectMocks
    private VoglanderClientDeviceSupplier    supplier;

    @BeforeEach
    void setUp() {
        lenient().when(clientProperties.getClientId()).thenReturn(CLIENT_ID);
        lenient().when(clientProperties.getDomain()).thenReturn(HOST);
        lenient().when(clientProperties.getPort()).thenReturn(5061);
        lenient().when(clientProperties.getRealm()).thenReturn(CLIENT_ID.substring(0, 8));
    }

    private void givenToHeader(String toUserId) throws Exception {
        SIPRequest request = new SIPRequest();
        ToHeader to = HEADER_FAC.createToHeader(
            ADDR_FAC.createAddress(ADDR_FAC.createSipURI(toUserId, HOST)), null);
        request.setHeader(to);
        when(requestEvent.getRequest()).thenReturn(request);
    }

    @Test
    @DisplayName("To = clientId → 通过（寻址到设备本身）")
    void accept_when_addressed_to_device_itself() throws Exception {
        givenToHeader(CLIENT_ID);
        assertThat(supplier.checkDevice(requestEvent)).isTrue();
    }

    @Test
    @DisplayName("To = 通道编码或他设备编码 → 拒绝（不走 Lab 兜底）")
    void reject_non_matching_to_header() throws Exception {
        givenToHeader(CLIENT_ID + "01");
        assertThat(supplier.checkDevice(requestEvent)).isFalse();
    }

    @Test
    @DisplayName("解析过程抛异常（request 为 null）→ 兜底返回 false，不外抛")
    void reject_and_swallow_on_exception() {
        when(requestEvent.getRequest()).thenReturn(null);
        assertThat(supplier.checkDevice(requestEvent)).isFalse();
    }
}
