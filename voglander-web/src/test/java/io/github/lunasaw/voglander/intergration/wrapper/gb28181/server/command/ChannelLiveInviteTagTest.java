package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import gov.nist.javax.sip.SipProviderImpl;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.gbproxy.server.transmit.cmd.strategy.impl.InviteCommandStrategy;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.sip.common.transmit.SipMessageTransmitter;
import io.github.lunasaw.sipgateway.core.api.CommandHandler;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommand;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommandResult;
import io.github.lunasaw.sipgateway.core.core.CommandHandlerRegistry;
import io.github.lunasaw.sipgateway.gb28181.handler.Gb28181WhitelistHandlers;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderDeviceSessionCache;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderServerDeviceSupplier;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sip.SipFactory;
import javax.sip.address.SipURI;
import javax.sip.header.CallIdHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChannelLiveInviteTagTest {
    @Test
    void formalLiveEntrySendsTaglessInviteToRegisteredChannelWithRealCallId() throws Exception {
        String device = "34020000001320000001";
        String channel = "34020000001310000001";
        String callId = "live-fixture@localhost";
        var stored = new DeviceDTO();
        stored.setDeviceId(device);
        stored.setIp("127.0.0.1");
        stored.setPort(15061);
        var manager = mock(DeviceManager.class);
        when(manager.getDtoByDeviceId(device)).thenReturn(stored);

        var supplier = new VoglanderServerDeviceSupplier();
        ReflectionTestUtils.setField(supplier, "deviceManager", manager);
        supplier.setServerFromDevice(FromDevice.getInstance("34020000002000000001", "127.0.0.1", 15060));
        var sessions = new VoglanderDeviceSessionCache(supplier);
        var sender = new ServerCommandSender(new CommandStrategyFactory(List.of(new InviteCommandStrategy())), supplier, sessions);
        var oldHandler = new Gb28181WhitelistHandlers(sender);
        var registry = mock(CommandHandlerRegistry.class);
        var handler = mock(CommandHandler.class);
        when(registry.require("gb28181.Invite.Play")).thenReturn(handler);
        when(handler.handle(any())).thenAnswer(invocation -> {
            GatewayCommand cmd = invocation.getArgument(0);
            return new GatewayCommandResult(oldHandler.invitePlay(cmd), cmd.type(), "fixture");
        });

        var provider = mock(SipProviderImpl.class);
        when(provider.getNewCallId()).thenReturn(SipFactory.getInstance().createHeaderFactory().createCallIdHeader(callId));
        var observed = new AtomicReference<Request>();
        try (var ctx = new AnnotationConfigApplicationContext();
             var layer = mockStatic(SipLayer.class);
             var transport = mockStatic(SipMessageTransmitter.class)) {
            ctx.getBeanFactory().registerSingleton("serverDeviceSupplier", supplier);
            ctx.getBeanFactory().registerSingleton("deviceSessionCache", sessions);
            ctx.getBeanFactory().registerSingleton("serverCommandSender", sender);
            ctx.getBeanFactory().registerSingleton("handlerRegistry", registry);
            var scanner = new ClassPathBeanDefinitionScanner(ctx, false);
            scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*\\.(VoglanderServerMediaCommand|ChannelLiveInviteCommand)")));
            scanner.scan(VoglanderServerMediaCommand.class.getPackageName());
            ctx.refresh();
            layer.when(SipLayer::getUdpSipProvider).thenReturn(provider);
            transport.when(() -> SipMessageTransmitter.transmitStatefulPreRegister(anyString(), any(), eq(callId), any()))
                .thenAnswer(invocation -> { observed.set(invocation.getArgument(1)); return null; });

            assertEquals(callId, ctx.getBean(VoglanderServerMediaCommand.class)
                .inviteRealTimePlayWithCallId(device, channel, "127.0.0.1", 31060, StreamModeEnum.UDP).getData());
            Request invite = observed.get();
            assertNotNull(invite);
            var requestUri = (SipURI) invite.getRequestURI();
            var to = (ToHeader) invite.getHeader(ToHeader.NAME);
            assertEquals(channel, requestUri.getUser());
            assertEquals("127.0.0.1", requestUri.getHost());
            assertEquals(15061, requestUri.getPort());
            assertEquals(channel, ((SipURI) to.getAddress().getURI()).getUser());
            assertEquals(callId, ((CallIdHeader) invite.getHeader(CallIdHeader.NAME)).getCallId());
            assertNotNull(((FromHeader) invite.getHeader(FromHeader.NAME)).getTag());
            assertNotNull(sessions.getToDevice(device).getToTag(), "ordinary lookup must not change globally");
            assertNull(to.getTag(), "a first live INVITE must leave the remote tag to the answering device");
            String ssrc = new String(invite.getRawContent(), java.nio.charset.StandardCharsets.US_ASCII).lines()
                .filter(line -> line.startsWith("y=")).findFirst().orElseThrow().substring(2);
            assertTrue(ssrc.matches("020000[0-9]{4}"));
            var subject = (javax.sip.header.SubjectHeader) invite.getHeader(javax.sip.header.SubjectHeader.NAME);
            assertEquals(channel + ":" + ssrc + ",34020000002000000001:0", subject.getSubject());
        }
    }
}
