package io.github.lunasaw.voglander.web.api.device;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.GbEventResultManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.device.vo.DeviceVO;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Only enrich the authorized detail response. Never write this projection into the mutable asset. */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.gb28181.event-results-enabled", havingValue = "true")
class GbEventResultView {
    private static final String FIELD = "gb28181EventResults";
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final HttpServletRequest request;
    private final AuthService auth;
    private final GbEventResultManager results;

    void apply(DeviceDTO device, DeviceVO view) {
        var type = DeviceAgreementEnum.getByType(device.getType());
        if (type != DeviceAgreementEnum.GB28181_IPC && type != DeviceAgreementEnum.GB28181_NVR) return;
        try {
            String original = view.getExtend();
            ObjectNode ext = original == null || original.isBlank()
                ? JSON.createObjectNode() : JSON.readValue(original, ObjectNode.class);
            if (ext == null) ext = JSON.createObjectNode();
            if (ext.remove(FIELD) != null) view.setExtend(JSON.writeValueAsString(ext));
            String header = request.getHeader("Authorization");
            String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : request.getParameter("token");
            var user = token == null ? null : auth.getUserByToken(token);
            if (user == null || user.getId() == null || !Integer.valueOf(1).equals(user.getStatus())
                || !auth.hasActiveRolePermission(user.getId(), "Device:Device:Query")) return;
            var latest = results.latest(device);
            if (latest.isEmpty()) return;
            ext.set(FIELD, JSON.valueToTree(latest));
            view.setExtend(JSON.writeValueAsString(ext));
            for (var entry : latest) {
                if (view.getExtendInfo() != null && "Response.SdCardStatus".equals(entry.type())
                    && device.getDeviceId().equals(entry.targetId())) {
                    view.getExtendInfo().setSdCardStatus(JSON.writeValueAsString(entry.result()));
                }
            }
        } catch (IOException | RuntimeException failure) {
            log.warn("GB28181 detail enrichment unavailable, cause={}", failure.getClass().getSimpleName());
        }
    }
}
