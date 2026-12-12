package io.github.lunasaw.voglander.service.image;

import java.util.HashSet;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionConfigDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import lombok.RequiredArgsConstructor;

/** Preserves the original camera snapshot without consulting mutable inventory. */
@Service
@RequiredArgsConstructor
public class ImageCollectionRetryTransaction {

    private final ImageCollectionConfigManager configs;

    public ImageCollectionConfigDTO snapshot(String taskId, JSONObject payload) {
        ImageCollectionConfigDTO source = read(taskId);
        JSONObject options = source.getCaptureOptions();
        if (!StringUtils.hasText(source.getDeviceId()) || !StringUtils.hasText(source.getChannelId())
            || !source.getDeviceId().equals(payload.get("deviceId"))
            || !source.getChannelId().equals(payload.get("channelId"))) {
            throw rejected();
        }
        // A rule child needs the scheduler's unique, authorized dispatch slot. A manual copy
        // cannot claim that slot, and dropping either marker would bypass the execution policy.
        if (payload.containsKey("regionRuleId") || (options != null && options.containsKey("regionRuleId"))) {
            throw rejected();
        }
        return source;
    }

    @Transactional(rollbackFor = Exception.class)
    public BizTaskCreateResultDTO create(ImageCollectionConfigDTO source, Supplier<BizTaskCreateResultDTO> insert) {
        // The task insert must arbitrate before any transactional reads (including on SQLite).
        BizTaskCreateResultDTO result = insert.get();
        String taskId = result.getAcceptedTask().getTaskId();
        if (result.isCreated()) {
            ImageCollectionConfigDTO copy = copySnapshot(source);
            copy.setTaskId(taskId);
            configs.create(copy);
        }
        requireSnapshot(taskId, source);
        return result;
    }

    public void requireSnapshot(String taskId, ImageCollectionConfigDTO source) {
        if (!copySnapshot(source).equals(copySnapshot(read(taskId)))) {
            throw rejected();
        }
    }

    private ImageCollectionConfigDTO read(String taskId) {
        ImageCollectionConfigDTO config;
        try {
            config = configs.getByTaskId(taskId);
        } catch (JSONException malformedSnapshot) {
            throw rejected();
        }
        if (config == null || !taskId.equals(config.getTaskId()) || !StringUtils.hasText(config.getRetentionPolicy())) {
            throw rejected();
        }
        JSONObject options = config.getCaptureOptions();
        if (options != null && options.containsKey("regionLineage")) {
            if (!(options.get("regionLineage") instanceof List<?> lineage) || lineage.isEmpty()
                || !(options.get("regionVersion") instanceof String version) || !StringUtils.hasText(version)) {
                throw rejected();
            }
            List<String> codes = configs.getRegionScope(taskId, version);
            if (codes.size() != lineage.size() || !new HashSet<>(codes).equals(new HashSet<>(lineage))) {
                throw rejected();
            }
        }
        return config;
    }

    private static ImageCollectionConfigDTO copySnapshot(ImageCollectionConfigDTO source) {
        var copy = new ImageCollectionConfigDTO();
        copy.setDeviceId(source.getDeviceId());
        copy.setChannelId(source.getChannelId());
        copy.setDeviceNameSnapshot(source.getDeviceNameSnapshot());
        copy.setChannelNameSnapshot(source.getChannelNameSnapshot());
        copy.setRetentionPolicy(source.getRetentionPolicy());
        if (source.getCaptureOptions() != null) {
            copy.setCaptureOptions(JSON.parseObject(JSON.toJSONString(source.getCaptureOptions())));
        }
        return copy;
    }

    private static ServiceException rejected() {
        return new ServiceException(ServiceExceptionEnum.TASK_RETRY_NOT_ALLOWED);
    }
}
