package io.github.lunasaw.voglander.service.vision.runtime;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.vision.VisionPipelinePermissions;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowRequest;
import lombok.RequiredArgsConstructor;

/** Rechecks the persisted actor's grants. Worker threads have no authenticated HTTP session. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
class VisionPipelineBindings {
    private final UserManager users;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final VisionReleaseService releases;
    private final VisionTemplateManager templates;

    record Checked(Binding binding, String deviceName, String channelName, CompiledExecutionPlan plan, JSONObject plugin) { }

    Checked check(String owner, String releaseId, String deviceId, String channelId, int interval, int ttl) {
        if (owner == null || !owner.matches("[1-9][0-9]{0,17}")) throw blocked();
        long actor = Long.parseLong(owner);
        if (actor != 1) requireCapturePermissions(actor);
        var release = releases.authorized(releaseId, owner, deviceId, channelId);
        if (actor == 1 && !templates.managed(release.release().orchestrationId())) {
            requireCapturePermissions(actor);
        }
        var device = devices.getByDeviceId(deviceId);
        var channel = channels.getDtoByDeviceId(deviceId, channelId);
        if (device == null || channel == null || !deviceId.equals(device.getDeviceId())
            || !channelId.equals(channel.getChannelId()) || !deviceId.equals(channel.getDeviceId())
            || !Integer.valueOf(DeviceConstant.Status.ONLINE).equals(device.getStatus())
            || !Integer.valueOf(DeviceConstant.Status.ONLINE).equals(channel.getStatus())) throw blocked();
        var binding = new Binding(owner, release.release().orchestrationId(), releaseId,
            release.plan().graphSha256(), release.plan().planSha256(), deviceId, channelId,
            "DEVICE_CHANNEL", interval, ttl);
        return new Checked(binding, device.getName(), channel.getName(), release.plan(),
            JSON.parseObject(release.contract().capabilities()));
    }

    Checked publishFlow(PluginFlowPort port, String owner, String root, String releaseId,
        FlowRequest request, CompiledExecutionPlan plan) {
        var camera = requireFlowCamera(owner, request.deviceId(), request.channelId());
        JSONObject pins = releases.flowPins(plan);
        var saved = port.publish(owner, root, releaseId, request.taskName(), plan);
        if (!plan.equals(releases.verifyFlow(saved, owner, releaseId)) || !root.equals(saved.orchestrationId())) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        return flowBinding(owner, root, releaseId, camera, request.intervalSeconds(), plan, pins);
    }

    Checked verifyFlow(PluginFlowPort port, String owner, JSONObject payload) {
        var source = payload.getJSONObject("source");
        var ref = payload.getJSONObject("orchestration");
        var camera = requireFlowCamera(owner, source.getString("deviceId"), source.getString("channelId"));
        String releaseId = ref.getString("releaseId");
        var release = port.published(owner, releaseId);
        var plan = releases.verifyFlow(release, owner, releaseId);
        if (!plan.graphSha256().equals(ref.get("graphSha256")) || !plan.planSha256().equals(ref.get("planSha256"))) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        var pins = releases.flowPins(plan);
        if (!pins.equals(payload.get("plugin"))) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
        }
        return flowBinding(owner, release.orchestrationId(), releaseId, camera,
            payload.getJSONObject("sampling").getIntValue("intervalSeconds"), plan, pins);
    }

    private VisionTemplateManager.Camera requireFlowCamera(String owner, String deviceId, String channelId) {
        // This is a direct device/channel lookup. It needs no granted person template or Python release.
        if (!"1".equals(owner) || !templates.enabled(1L)) throw blocked();
        var camera = templates.camera(deviceId, channelId);
        if (camera == null || !camera.online() || !deviceId.equals(camera.deviceId())
            || !channelId.equals(camera.channelId())) throw blocked();
        return camera;
    }

    private static Checked flowBinding(String owner, String root, String releaseId, VisionTemplateManager.Camera camera,
        int interval, CompiledExecutionPlan plan, JSONObject pins) {
        var binding = new Binding(owner, root, releaseId, plan.graphSha256(), plan.planSha256(), camera.deviceId(),
            camera.channelId(), "DEVICE_CHANNEL", interval, VisionPipelineTaskService.FLOW_FRAME_TTL);
        return new Checked(binding, camera.deviceName(), camera.channelName(), plan, pins);
    }

    Checked verify(String owner, JSONObject payload) {
        var ref = payload.getJSONObject("orchestration");
        var source = payload.getJSONObject("source");
        var sampling = payload.getJSONObject("sampling");
        if (payload.containsKey("planJson") || payload.containsKey("fencingToken")
            || !"DEVICE_CHANNEL".equals(source.getString("sourceMode"))) throw blocked();
        var checked = check(owner, ref.getString("releaseId"), source.getString("deviceId"),
            source.getString("channelId"), sampling.getIntValue("intervalSeconds", 5),
            sampling.getIntValue("frameTtlSeconds", 900));
        if (!checked.plan().graphSha256().equals(ref.getString("graphSha256"))
            || !checked.plan().planSha256().equals(ref.getString("planSha256"))) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        if (!checked.plugin().equals(payload.get("plugin"))) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID);
        }
        return checked;
    }

    private void requireCapturePermissions(long actor) {
        for (String permission : VisionPipelinePermissions.REQUIRED) {
            if (!users.hasEnabledUserGrant(actor, permission)) throw blocked();
        }
    }

    private static VisionRuntimeException blocked() {
        return new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
    }
}
