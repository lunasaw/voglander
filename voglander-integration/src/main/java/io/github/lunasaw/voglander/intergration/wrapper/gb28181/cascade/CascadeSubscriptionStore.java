package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.gbproxy.client.transmit.request.subscribe.SubscriptionDialogs;
import io.github.lunasaw.gbproxy.client.transmit.request.subscribe.SubscriptionDialogs.Checkpoint;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeSubscribeDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 恢复已验证上级对同一订阅的续订，不能从历史记录主动创建订阅。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
class CascadeSubscriptionStore implements SubscriptionDialogs.Storage {
    private static final String FIELD = "sipDialog";
    private final CascadeSubscribeManager subscriptions;

    @Override
    public Checkpoint active(String peer, String command) {
        var row = current(peer, command);
        if (row == null || !StringUtils.hasText(row.getCallId()) || !StringUtils.hasText(row.getExtend())) return null;
        var dialog = JSON.parseObject(row.getExtend()).getObject(FIELD, Checkpoint.class);
        return dialog != null && row.getCallId().equals(dialog.call()) && Objects.equals(row.getSn(), dialog.serial())
            ? dialog : null;
    }

    @Override
    public void save(Checkpoint checkpoint) {
        var row = current(checkpoint.peer(), checkpoint.command());
        if (row == null || !Objects.equals(row.getSn(), checkpoint.serial())) return;
        JSONObject extra = StringUtils.hasText(row.getExtend()) ? JSON.parseObject(row.getExtend()) : new JSONObject();
        extra.put(FIELD, checkpoint);
        subscriptions.saveDialog(row, checkpoint.call(), JSON.toJSONString(extra));
    }

    private CascadeSubscribeDTO current(String peer, String command) {
        if (!StringUtils.hasText(peer) || command == null) return null;
        var type = switch (command) {
            case "Catalog" -> SubType.CATALOG;
            case "Alarm" -> SubType.ALARM;
            case "MobilePosition" -> SubType.MOBILE_POSITION;
            case "PTZPosition" -> SubType.PTZ_POSITION;
            default -> null;
        };
        if (type == null) return null;
        var row = subscriptions.getByPlatformAndType(peer, type);
        return row != null && Integer.valueOf(CascadeConstant.SubStatus.ACTIVE).equals(row.getStatus())
            && row.getExpireTime() != null && row.getExpireTime().isAfter(LocalDateTime.now()) ? row : null;
    }
}
