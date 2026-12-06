package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.luna.common.text.RandomStrUtil;
import io.github.lunasaw.gb28181.common.entity.enums.CmdTypeEnum;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceKeepLiveNotify;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.event.SipSubscribe;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** SIP transaction callbacks are attached before send, so even a fast 2xx cannot be missed. */
@Component
@RequiredArgsConstructor
public class CascadeKeepaliveSender {
    private final ClientCommandSender sender;

    CompletableFuture<Boolean> send(FromDevice from, ToDevice to) {
        var reply = new CompletableFuture<Boolean>();
        var body = new DeviceKeepLiveNotify(CmdTypeEnum.KEEPALIVE.getType(), RandomStrUtil.getValidationCode(), from.getUserId());
        body.setStatus("OK");
        String callId = sender.send(CommandContext.builder().role("client").commandType("MESSAGE")
            .fromDevice(from).toDevice(to).body(body)
            .okEvent(ignored -> reply.complete(true)).errorEvent(ignored -> reply.complete(false)).build());
        return reply.completeOnTimeout(false, 4, TimeUnit.SECONDS).whenComplete((result, error) -> {
            if (callId != null) {
                SipSubscribe.removeOkSubscribe(callId);
                SipSubscribe.removeErrorSubscribe(callId);
            }
        });
    }
}
