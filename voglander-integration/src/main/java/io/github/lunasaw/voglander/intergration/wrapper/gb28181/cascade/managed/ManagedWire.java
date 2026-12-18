package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import java.util.HashMap;
import java.util.Map;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;

/** Fixed control records contain nested objects, canonical identifiers, integers and explicit nulls. */
public final class ManagedWire {
    private ManagedWire() {}

    public static byte[] encode(Object message) {
        return JSON.toJSONBytes(message, JSONWriter.Feature.WriteNulls);
    }

    public static <T> T decode(byte[] input, Class<T> type) {
        try (var reader = JSONReader.of(input)) {
            var fields = fields(reader, 0);
            if (!reader.isEnd()) throw invalid();
            var decoded = JSON.parseObject(input, type, JSONReader.Feature.ErrorOnUnknownProperties,
                JSONReader.Feature.DisableReferenceDetect, JSONReader.Feature.DisableSingleQuote,
                JSONReader.Feature.ErrorOnNotSupportAutoType, JSONReader.Feature.ErrorOnNullForPrimitives);
            // Reject missing fields, coercion and noncanonical UUIDs independently of the reader's defaults.
            if (decoded == null || !fields.equals(JSON.parseObject(encode(decoded)))) throw invalid();
            return decoded;
        } catch (JSONException malformed) {
            throw invalid();
        }
    }

    private static Map<String, Object> fields(JSONReader reader, int depth) {
        if (depth > 3 || !reader.nextIfObjectStart()) throw invalid();
        Map<String, Object> result = new HashMap<>();
        while (!reader.nextIfObjectEnd()) {
            if (reader.current() != '"') throw invalid();
            String key = reader.readFieldName();
            if (key == null || result.containsKey(key)) throw invalid();
            Object value;
            if (reader.current() == '{') value = fields(reader, depth + 1);
            else if (reader.current() == '"') value = reader.readString();
            else if (reader.nextIfNull()) value = null;
            else if (reader.isNumber()) value = reader.readNumber();
            else throw invalid();
            result.put(key, value);
        }
        return result;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid managed protocol record");
    }
}
