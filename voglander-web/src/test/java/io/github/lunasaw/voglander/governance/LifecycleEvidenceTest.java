package io.github.lunasaw.voglander.governance;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.service.stream.impl.PushProxyBizServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercise the real branches. Strict mode fails on observed historical risks. */
class LifecycleEvidenceTest {
    private static final String LAB_MEDIA_PUSH_SERVICE =
        "io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService";
    private static final String LAB_PUSH_PROPERTIES =
        "io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabPushProperties";

    private final PushProxyManager proxies = mock(PushProxyManager.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final PushProxyZlmWrapperService remote = mock(PushProxyZlmWrapperService.class);
    private final PushProxyBizServiceImpl service = new PushProxyBizServiceImpl();
    private final PushProxyDTO dto = new PushProxyDTO();

    LifecycleEvidenceTest() {
        ReflectionTestUtils.setField(service, "pushProxyManager", proxies);
        ReflectionTestUtils.setField(service, "mediaNodeManager", nodes);
        ReflectionTestUtils.setField(service, "zlmWrapperService", remote);
        dto.setId(42L);
        dto.setServerId("fixture");
        dto.setProxyKey("existing");
        when(proxies.get(dto)).thenReturn(dto);
    }

    private static void risk(String name, boolean present) {
        System.out.println(name + " risk=" + present);
        if (Boolean.getBoolean("governance.lifecycle.strict")) assertFalse(present, name);
    }

    @Test
    void stopWithoutRemoteConfirmation() {
        MediaNodeDTO node = new MediaNodeDTO();
        node.setEnabled(true);
        when(nodes.getDTOByServerId("fixture")).thenReturn(node);
        when(remote.deletePushProxy(any())).thenReturn(null);
        boolean reported = service.stopPushProxy(dto);
        verify(remote).deletePushProxy(any());
        boolean offline = mockingDetails(proxies).getInvocations().stream()
            .anyMatch(i -> i.getMethod().getName().equals("updatePushProxyOnlineStatus")
                && Long.valueOf(42).equals(i.getArgument(0)) && Integer.valueOf(0).equals(i.getArgument(1)));
        risk("[MEDIA-01 V07] unknown stop reported as success or offline", reported || offline);
    }

    @Test
    void statusChangeWithMissingNode() {
        dto.setStatus(1);
        when(proxies.updatePushProxy(eq(dto), anyString())).thenReturn(false, true);
        assertFalse(service.updatePushProxyStatus(dto));
        verifyNoInteractions(nodes, remote);
        boolean reported = service.updatePushProxyStatus(dto);
        verify(nodes).getDTOByServerId("fixture");
        verifyNoInteractions(remote);
        risk("[MEDIA-01 V08] missing node but success", reported);
    }

    @Test
    void deletionPredicate() {
        MediaNodeManager manager = new MediaNodeManager();
        MediaNodeService storage = mock(MediaNodeService.class);
        ReflectionTestUtils.setField(manager, "mediaNodeService", storage);
        AtomicBoolean unfiltered = new AtomicBoolean();
        when(storage.list(any(Wrapper.class))).thenAnswer(invocation -> {
            Wrapper<?> predicate = invocation.getArgument(0);
            unfiltered.set(predicate.isEmptyOfWhere());
            return List.of();
        });
        MediaNodeDO selector = new MediaNodeDO();
        selector.setServerId("fixture");
        manager.deleteMediaNodeByCondition(selector);
        verify(storage).list(any(Wrapper.class));
        assertFalse(unfiltered.get());
        MediaNodeDO onlyId = new MediaNodeDO();
        onlyId.setId(42L);
        manager.deleteMediaNodeByCondition(onlyId);
        risk("[TX-01 V06] id-only input reaches unfiltered query", unfiltered.get());
    }

    @Test
    void explicitLabSwitch() throws ClassNotFoundException {
        ClassLoader loader = getClass().getClassLoader();
        boolean hasService = loader.getResource(LAB_MEDIA_PUSH_SERVICE.replace('.', '/') + ".class") != null;
        boolean hasProps = loader.getResource(LAB_PUSH_PROPERTIES.replace('.', '/') + ".class") != null;
        assertEquals(hasService, hasProps, "LabMediaPushService 与 LabPushProperties 必须同时存在或同时退役");
        if (!hasService) {
            return;
        }
        Class<?> serviceType = Class.forName(LAB_MEDIA_PUSH_SERVICE, false, loader);
        Class<?> propsType = Class.forName(LAB_PUSH_PROPERTIES, false, loader);
        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(propsType).withBean(VoglanderSipClientProperties.class)
            .withUserConfiguration(serviceType);
        runner.run(ctx -> assertTrue(ctx.getBeansOfType(serviceType).isEmpty()));
        for (String value : List.of("true", "false", "invalid", "true")) {
            runner.withPropertyValues("voglander.protocol-lab.enabled=" + value)
                .run(ctx -> assertEquals(value.equals("true") ? 1 : 0, ctx.getBeansOfType(serviceType).size()));
        }
    }
}
