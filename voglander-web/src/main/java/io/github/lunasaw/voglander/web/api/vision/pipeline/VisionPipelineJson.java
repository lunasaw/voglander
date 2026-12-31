package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateHttp.invalid;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;

/** Bounded request grammar. Decode only scalar strings so object references and type hints stay inert. */
final class VisionPipelineJson {
    private static final int LIMIT = 8192;
    private static final String STRING = "\"(?:[^\"\\\\\\x00-\\x1f]++|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\"";
    private static final String NUMBER = "-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?";
    private static final Pattern TOKEN = Pattern.compile("[ \\r\\n\\t]*+(" + STRING + "|" + NUMBER
        + "|true|false|null|[{}\\[\\]:,]|\\z)");

    private final Matcher tokens;
    private String token;

    private VisionPipelineJson(String text) {
        tokens = TOKEN.matcher(text);
        advance();
    }

    static JSONObject read(HttpServletRequest request) {
        try {
            var type = MediaType.parseMediaType(request.getContentType());
            if (!"application".equals(type.getType()) || !"json".equals(type.getSubtype())
                || type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset())) throw invalid();
            byte[] bytes = request.getInputStream().readNBytes(LIMIT + 1);
            if (bytes.length == 0 || bytes.length > LIMIT) throw invalid();
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var reader = new VisionPipelineJson(text);
            if (!(reader.value(0) instanceof JSONObject object) || !reader.token.isEmpty()) throw invalid();
            return object;
        } catch (IOException | IllegalArgumentException | ArithmeticException | JSONException malformed) {
            throw invalid();
        }
    }

    private Object value(int depth) {
        if (depth > 6 || token.isEmpty()) throw invalid();
        if (take("{")) {
            var object = new JSONObject();
            if (take("}")) return object;
            do {
                String name = string();
                if (object.containsKey(name) || !take(":")) throw invalid();
                object.put(name, value(depth + 1));
            } while (take(","));
            if (!take("}")) throw invalid();
            return object;
        }
        if (take("[")) {
            var array = new JSONArray();
            if (take("]")) return array;
            do {
                array.add(value(depth + 1));
            } while (take(","));
            if (!take("]")) throw invalid();
            return array;
        }
        if (token.startsWith("\"")) return string();
        if (take("true")) return true;
        if (take("false")) return false;
        if (take("null")) return null;
        String number = token;
        advance();
        if (number.indexOf('.') >= 0 || number.indexOf('e') >= 0 || number.indexOf('E') >= 0) {
            return new BigDecimal(number);
        }
        var integer = new BigInteger(number);
        if (integer.bitLength() < 32) return integer.intValue();
        if (integer.bitLength() < 64) return integer.longValue();
        return integer;
    }

    private String string() {
        if (!token.startsWith("\"")) throw invalid();
        String result = JSON.parseObject(token, String.class);
        if (result.codePoints().anyMatch(code -> Character.getType(code) == Character.SURROGATE)) throw invalid();
        advance();
        return result;
    }

    private boolean take(String expected) {
        if (!token.equals(expected)) return false;
        advance();
        return true;
    }

    private void advance() {
        if (!tokens.lookingAt()) throw invalid();
        token = tokens.group(1);
        tokens.region(tokens.end(), tokens.regionEnd());
    }
}
