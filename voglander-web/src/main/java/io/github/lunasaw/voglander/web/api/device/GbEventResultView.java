package io.github.lunasaw.voglander.web.api.device;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.GbEventResultManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.device.vo.DeviceVO;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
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
    private final HttpServletRequest request;
    private final AuthService auth;
    private final GbEventResultManager results;

    void apply(DeviceDTO device, DeviceVO view) {
        var type = DeviceAgreementEnum.getByType(device.getType());
        if (type != DeviceAgreementEnum.GB28181_IPC && type != DeviceAgreementEnum.GB28181_NVR) return;
        try {
            var ext = extension(view.getExtend());
            if (ext.containsKey(FIELD)) {
                ext.remove(FIELD);
                view.setExtend(JSON.toJSONString(ext, JSONWriter.Feature.WriteNulls));
            }
            String header = request.getHeader("Authorization");
            String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : request.getParameter("token");
            var user = token == null ? null : auth.getUserByToken(token);
            if (user == null || user.getId() == null || !Integer.valueOf(1).equals(user.getStatus())
                || !auth.hasActiveRolePermission(user.getId(), "Device:Device:Query")) return;
            var latest = results.latest(device);
            if (latest.isEmpty()) return;
            ext.put(FIELD, latest);
            view.setExtend(JSON.toJSONString(ext, JSONWriter.Feature.WriteNulls));
            for (var entry : latest) {
                if (view.getExtendInfo() != null && "Response.SdCardStatus".equals(entry.type())
                    && device.getDeviceId().equals(entry.targetId())) {
                    view.getExtendInfo().setSdCardStatus(JSON.toJSONString(entry.result(), JSONWriter.Feature.WriteNulls));
                }
            }
        } catch (RuntimeException failure) {
            log.warn("GB28181 detail enrichment unavailable, cause={}", failure.getClass().getSimpleName());
        }
    }

    // Retain old fields, reject duplicates and leave client-supplied references inert.
    private static Map<String, Object> extension(String original) {
        if (original == null || original.isBlank() || "null".equals(original.trim())) return new LinkedHashMap<>();
        var context = new JSONReader.Context(JSONReader.Feature.DisableReferenceDetect,
            JSONReader.Feature.DisableSingleQuote, JSONReader.Feature.ErrorOnNotSupportAutoType);
        context.setObjectSupplier(UniqueFields::new);
        try (var reader = JSONReader.of(original, context)) {
            if (!reader.isObject()) throw new IllegalArgumentException("Invalid device extension");
            var fields = reader.readObject();
            if (!reader.isEnd()) throw new IllegalArgumentException("Unexpected trailing device data");
            return fields;
        }
    }

    private static final class UniqueFields extends LinkedHashMap<String, Object> {
        @Override
        public Object put(String name, Object value) {
            if (containsKey(name)) throw new IllegalArgumentException("Duplicate device extension field");
            return super.put(name, value);
        }
    }
}
