package io.github.lunasaw.voglander.web.api.orchestration;

import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.*;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RegionalMediaControllerTest {
    @Test
    void existingOnvifCascadePreviewUsesSameRegionalNodeAndNoSecretInResult() {
        var devices = mock(DeviceManager.class);
        var platforms = mock(CascadePlatformManager.class);
        var bindings = mock(CascadeChannelManager.class);
        var nodes = mock(MediaNodeManager.class);
        var sessions = mock(MediaSessionManager.class);
        var d=new DeviceDTO();
        d.setType(3);
        var p=new CascadePlatformDTO();
        p.setRegisterStatus(1);
        var b=new CascadeChannelDTO();
        b.setLocalDeviceId("onvif-example");
        var east=new MediaNodeDTO();
        east.setEnabled(true);
        east.setStatus(1);
        east.setSecret("test-placeholder-must-not-be-serialized");
        when(devices.getDtoByDeviceId("onvif-example")).thenReturn(d);
        when(platforms.getByPlatformId("cascade-upper")).thenReturn(p);
        when(bindings.getByPlatformAndChannel("cascade-upper","ONVIF1")).thenReturn(b);
        when(nodes.getDTOByServerId("east01")).thenReturn(east);
        when(sessions.countActiveSessionsByNode("east01")).thenReturn(2);
        var props = new RegionalMediaProperties();
        props.setPreviewEnabled(true);
        props.setDeviceRegions(Map.of("onvif-example","east"));
        props.setFallbacks(Map.of("east",List.of("south")));
        props.setNodes(Map.of("east01",new RegionalMediaProperties.NodePolicy("east",30,false,Set.of(ONVIF_PULL,GB_SEND))));
        var store=mock(io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore.class);
        var admission=mock(io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions.class);
        var api=new RegionalMediaController(props,devices,platforms,bindings,nodes,sessions,store,admission);
        var result=api.plan("onvif-example","cascade-upper","ONVIF1");
        assertEquals(0,result.getCode());
        assertEquals("east01", result.getData().decision().nodeId());
        assertEquals(1, result.getData().registrationStatus());
        assertTrue(result.getData().readOnly());
        assertFalse(result.getData().toString().contains(east.getSecret()));
        assertEquals(404,api.plan("onvif-example","cascade-upper","OTHER").getCode());
        verify(nodes).getDTOByServerId("east01");
        verify(sessions).countActiveSessionsByNode("east01");
        verifyNoMoreInteractions(nodes, sessions);
    }

    @Test
    void routingEndpointsRejectQueryTokensBeforeDereferencingUser() throws Exception {
        var auth=mock(AuthService.class);
        var request=new MockHttpServletRequest("GET","/api/v1/media-orchestration/plan");
        request.setServletPath("/api/v1/media-orchestration/plan");
        request.setParameter("token","query-placeholder");
        var response=new MockHttpServletResponse();
        assertFalse(new JwtAuthInterceptor(auth).preHandle(request,response,new Object()));
        assertEquals(401,response.getStatus());
        verifyNoInteractions(auth);
    }
}
