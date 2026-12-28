package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.Map;
import java.util.concurrent.Executor;

import javax.sip.ClientTransaction;
import javax.sip.ResponseEvent;
import javax.sip.header.AuthorizationHeader;
import javax.sip.address.SipURI;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import lombok.extern.slf4j.Slf4j;

/**
 * SDK 1.8.10 的注册成功和失败事件不携带 Call-ID，无法区分同号的两次注册。
 * 在原 SIP 监听点读取 REGISTER 响应的 Call-ID 与 To，不消费报文，认证与重定向仍由 SDK 处理。
 */
@Slf4j
@Component
public class CascadeClientRegisterListener {

    private final CascadeClientScheduler scheduler;
    private final ApplicationEventPublisher publisher;
    private final Executor executor;

    public CascadeClientRegisterListener(CascadeClientScheduler scheduler, ApplicationEventPublisher publisher,
                                         @Qualifier("sipNotifierExecutor") Executor executor) {
        this.scheduler = scheduler;
        this.publisher = publisher;
        this.executor = executor;
    }

    public void onResponse(ResponseEvent event) {
        try {
            observeRegistration(event);
        } catch (RuntimeException e) {
            // 观察器异常不能阻断原监听器对响应的分发。
            log.warn("级联注册响应观察失败: type={}", e.getClass().getSimpleName());
        }
    }

    private void observeRegistration(ResponseEvent event) {
        Response response = event.getResponse();
        if (response == null || !(response.getHeader(CSeqHeader.NAME) instanceof CSeqHeader seq)
            || !Request.REGISTER.equals(seq.getMethod())) return;
        int code = response.getStatusCode();
        if (code < 200 || code > 699 || code == Response.MOVED_PERMANENTLY || code == Response.MOVED_TEMPORARILY) return;
        if (code == Response.UNAUTHORIZED) {
            // 首个挑战由 SDK 处理，只有已携带认证头的事务被拒绝时才结束本轮。
            ClientTransaction tx = event.getClientTransaction();
            Request original = tx == null ? null : tx.getRequest();
            if (original == null || original.getHeader(AuthorizationHeader.NAME) == null) return;
        }
        if (!(response.getHeader(CallIdHeader.NAME) instanceof CallIdHeader id)
            || !(response.getHeader(ToHeader.NAME) instanceof ToHeader to) || to.getAddress() == null
            || !(to.getAddress().getURI() instanceof SipURI uri)) return;
        String callId = id.getCallId();
        String userId = uri.getUser();
        if (callId == null || callId.isBlank() || userId == null || userId.isBlank()) return;

        int status = code == Response.OK ? RegisterStatus.ONLINE : RegisterStatus.FAILED;
        executor.execute(() -> scheduler.completeRegistration(userId, callId, status, code == Response.UNAUTHORIZED, platformId -> {
            publisher.publishEvent(new SseRelayEvent("cascade.register", Map.of(
                "platformId", platformId, "registerStatus", status, "ts", System.currentTimeMillis())));
            log.info("级联注册结果: platformId={}, statusCode={}", platformId, code);
        }));
    }
}
