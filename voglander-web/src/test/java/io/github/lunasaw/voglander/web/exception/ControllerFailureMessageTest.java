package io.github.lunasaw.voglander.web.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.SocketException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.MissingServletRequestParameterException;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.web.api.zlm.PushProxyController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;

class ControllerFailureMessageTest {
    private final PushProxyManager manager = mock(PushProxyManager.class);

    private MockMvc endpoint(boolean aspect) {
        var controller = new PushProxyController();
        ReflectionTestUtils.setField(controller, "pushProxyManager", manager);
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object target = aspect ? factory.getProxy() : controller;
        return MockMvcBuilders.standaloneSetup(target).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private void check(MockMvc mvc, long id, Exception error, int http, int code, String message) throws Exception {
        when(manager.getById(id)).thenAnswer(call -> { throw error; });
        mvc.perform(get("/api/v1/push-proxy/get/{id}", id))
            .andExpect(status().is(http))
            .andExpect(jsonPath("$.code").value(code))
            .andExpect(jsonPath("$.msg").value(message))
            .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
    }

    @Test
    void unknownExceptionsUseStableTextWithAndWithoutAspect() throws Exception {
        long id = 1;
        for (boolean aspect : List.of(false, true)) {
            var mvc = endpoint(aspect);
            for (Exception failure : List.of(new IllegalStateException("unexpected-state"),
                new Exception("unexpected-checked"), new RuntimeException(), new Exception())) {
                check(mvc, id++, failure, 200, 500, "系统异常，请稍后重试");
            }
        }
    }

    @Test
    void authenticationBusinessAndParameterMessagesStayDistinct() throws Exception {
        long id = 1;
        for (boolean aspect : List.of(false, true)) {
            var mvc = endpoint(aspect);
            var auth = ServiceExceptionEnum.LOGIN_REQUIRED;
            var failure = new ServiceException(auth);
            check(mvc, id++, failure, 401, auth.getCode(), failure.getMessage());
            check(mvc, id++, new ServiceException(600005, "业务提示"), 200, 600005, "业务提示");
            check(mvc, id++, new IllegalArgumentException("参数提示"), 200, 500, "参数提示");
        }
    }

    @Test
    void advicePreservesMissingParametersNetworkAndDisconnectHandling() throws Exception {
        var mvc = endpoint(false);
        var parameter = new MissingServletRequestParameterException("app", "String");
        check(mvc, 1, parameter, 200, 500, parameter.getMessage());
        var failure = new RuntimeException("network", new SocketException("socket"));
        check(mvc, 2, failure, 200, 500, "网络连接异常，请稍后重试");
        when(manager.getById(3L)).thenThrow(new IllegalStateException("Broken pipe"));
        mvc.perform(get("/api/v1/push-proxy/get/3")).andExpect(status().isOk()).andExpect(content().string(""));
        var handler = new GlobalExceptionHandler();
        var request = new MockHttpServletRequest("POST", "/zlm/api/test");
        assertEquals("ZLM媒体服务器连接失败，请检查服务状态", handler.handleRuntimeException(failure, request).getMsg());
        assertNull(handler.handleException(new Exception(new SocketException("Connection reset")), request));
    }
}
