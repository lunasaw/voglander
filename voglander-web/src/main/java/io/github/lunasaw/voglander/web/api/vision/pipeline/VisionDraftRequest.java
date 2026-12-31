package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateHttp.invalid;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;

/** Small flat JSON request objects. Decode names before checking for duplicates, including escaped names. */
final class VisionDraftRequest {
    private static final int LIMIT = 8192;
    // FastJSON accepts extensions such as single quotes and trailing commas. Only flat JSON fields are allowed.
    private static final String WS = "[ \\t\\r\\n]*+";
    private static final String STRING = "\\\"(?:[^\\\"\\\\\\x00-\\x1f]++|\\\\(?:[\\\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\\\"";
    private static final String NUMBER = "-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?";
    private static final String FIELD = WS + STRING + WS + ":" + WS + "(?:" + STRING + "|" + NUMBER + ")" + WS;
    private static final Pattern OBJECT = Pattern.compile(WS + "\\{" + FIELD + "(?:," + FIELD + "){0,2}\\}" + WS);

    private VisionDraftRequest() { }

    static String templateName(String name) {
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 64 || space(name.codePointAt(0))
            || space(name.codePointBefore(name.length())) || name.codePoints().anyMatch(code ->
                Character.isISOControl(code) || Character.getType(code) == Character.SURROGATE)) throw invalid();
        return name;
    }

    private static boolean space(int code) {
        return Character.isWhitespace(code) || Character.isSpaceChar(code) || code == 0xfeff;
    }

    static <T extends Record> T read(HttpServletRequest request, Class<T> type, Validator validator) {
        try {
            var content = MediaType.parseMediaType(request.getContentType());
            if (!"application".equals(content.getType()) || !"json".equals(content.getSubtype())
                || content.getCharset() != null && !StandardCharsets.UTF_8.equals(content.getCharset())) throw invalid();
            byte[] body = request.getInputStream().readNBytes(LIMIT + 1);
            if (body.length == 0 || body.length > LIMIT) throw invalid();
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            if (!OBJECT.matcher(text).matches()) throw invalid();
            var reader = new JSONReader.Context(JSONReader.Feature.DisableReferenceDetect);
            reader.setMaxLevel(1);
            reader.setObjectSupplier(Fields::new);
            if (!(JSON.parse(text, reader) instanceof Fields input)) throw invalid();
            var fields = type.getRecordComponents();
            if (fields.length != input.size()) throw invalid();
            for (var field : fields) {
                Object value = input.get(field.getName());
                if (field.getType() == BigDecimal.class && value instanceof Number) continue;
                if (!field.getType().isInstance(value)) throw invalid();
            }
            T result = input.to(type);
            if (!validator.validate(result).isEmpty()) throw invalid();
            return result;
        } catch (IOException | IllegalArgumentException | JSONException | ArithmeticException malformed) {
            throw invalid();
        }
    }

    private static final class Fields extends JSONObject {
        @Override
        public Object put(String key, Object value) {
            if (containsKey(key) || size() >= 3) throw invalid();
            return super.put(key, value);
        }
    }
}
