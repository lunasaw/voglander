package io.github.lunasaw.voglander.governance;

import java.beans.Introspector;
import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import org.springframework.http.HttpEntity;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Static declarations only. No bean construction, database access or live object serialization. */
final class ContractTypes {
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final ObjectMapper mapper = JSON.copy()
        .setTypeFactory(com.fasterxml.jackson.databind.type.TypeFactory.defaultInstance()
            .withCache(new com.fasterxml.jackson.databind.util.LRUMap<>(16, 256)));
    final Map<String, Object> schemas = new TreeMap<>();
    private final List<Class<?>> stack = new ArrayList<>();

    static Object value(Object v) throws Exception {
        if (v instanceof Class<?> c) return c.getName();
        if (v instanceof Enum<?> e) return e.name();
        if (v instanceof Annotation a) return attributes(a);
        if (v.getClass().isArray()) {
            var list = new ArrayList<>();
            for (int i = 0; i < Array.getLength(v); i++) list.add(value(Array.get(v, i)));
            return list;
        }
        return v;
    }

    static Map<String, Object> attributes(Annotation a) throws Exception {
        var result = new TreeMap<String, Object>();
        for (Method m : a.annotationType().getDeclaredMethods()) {
            Object v = m.invoke(a);
            if (!Objects.deepEquals(m.getDefaultValue(), v)) result.put(m.getName(), value(v));
        }
        return result;
    }

    static Map<String, Object> annotations(Annotation[] annotations) throws Exception {
        var result = new TreeMap<String, Object>();
        for (var a : annotations) {
            String name = a.annotationType().getName();
            if (name.startsWith("com.fasterxml.jackson.") || name.startsWith("com.alibaba.fastjson")
                    || name.startsWith("jakarta.validation.") || name.startsWith("org.springframework.format.")
                    || name.startsWith("org.springframework.security.") || name.startsWith("jakarta.annotation.security.")
                    || name.startsWith("org.springframework.validation.") || name.startsWith("org.springframework.boot.autoconfigure.condition.")
                    || name.startsWith("io.github.lunasaw.") || name.endsWith(".ResponseStatus")
                    || name.endsWith(".CrossOrigin") || name.endsWith(".Profile"))
                result.put(name, attributes(a));
        }
        return result;
    }

    Object model(java.lang.reflect.Type t, String mode) throws Exception {
        // AjaxResult<T> extends HashMap<String, Object>, so Jackson MapType.equals ignores <T> and
        // collides ResponseEntity<AjaxResult> with ResponseEntity<AjaxResult<Void>> in TypeFactory cache.
        if (t instanceof java.lang.reflect.ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            if (raw == AjaxResult.class) {
                var args = pt.getActualTypeArguments();
                return Map.of("envelope", Map.of(AjaxResult.CODE_TAG, "int",
                    AjaxResult.MSG_TAG, "string", AjaxResult.DATA_TAG,
                    args.length == 1 ? model(args[0], mode) : "dynamic"));
            }
            if (isWrapper(raw)) {
                var args = pt.getActualTypeArguments();
                return args.length == 1 ? model(args[0], mode) : "dynamic";
            }
        }
        return describe(mapper.constructType(t), mode);
    }

    private static boolean isWrapper(Class<?> c) {
        return HttpEntity.class.isAssignableFrom(c) || c == Optional.class
            || java.util.concurrent.Callable.class.isAssignableFrom(c)
            || c.getName().equals("org.springframework.web.context.request.async.DeferredResult");
    }

    private Object describe(JavaType t, String mode) throws Exception {
        if (t == null || t.isJavaLangObject()) return "dynamic";
        Class<?> c = t.getRawClass();
        if (c == AjaxResult.class) return Map.of("envelope", Map.of(AjaxResult.CODE_TAG, "int",
            AjaxResult.MSG_TAG, "string", AjaxResult.DATA_TAG, describe(t.containedType(0), mode)));
        if (isWrapper(c))
            return describe(t.containedType(0), mode);
        if (c == byte[].class || MultipartFile.class.isAssignableFrom(c)
                || org.springframework.core.io.Resource.class.isAssignableFrom(c)
                || org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody.class.isAssignableFrom(c))
            return "binary";
        if (SseEmitter.class.isAssignableFrom(c)) return "SSE";
        if (t.isArrayType() || t.isCollectionLikeType()) return Map.of("items", describe(t.getContentType(), mode));
        if (t.isMapLikeType()) return Map.of("keys", describe(t.getKeyType(), mode), "values", describe(t.getContentType(), mode));
        if (c.isEnum()) {
            var constants = new TreeMap<String, Object>();
            for (var f : c.getDeclaredFields()) if (f.isEnumConstant()) constants.put(f.getName(), annotations(f.getAnnotations()));
            return Map.of("enum", constants, "annotations", annotations(c.getAnnotations()));
        }
        if (c.isPrimitive() || c.getName().startsWith("java.") || c.getName().startsWith("jakarta.")
                || c.getName().startsWith("org.springframework.")) return c.getName();
        if (stack.contains(c)) return Map.of("recursiveDepth", stack.size() - stack.indexOf(c));
        stack.add(c);
        var fields = new TreeMap<String, Object>();
        if ("form".equals(mode)) {
            for (var p : Introspector.getBeanInfo(c, Object.class).getPropertyDescriptors()) {
                if (p.getWriteMethod() == null) continue;
                var attrs = annotations(p.getWriteMethod().getAnnotations());
                for (Class<?> owner = c; owner != null; owner = owner.getSuperclass()) {
                    try { attrs.putAll(annotations(owner.getDeclaredField(p.getName()).getAnnotations())); }
                    catch (NoSuchFieldException ignored) { /* computed property */ }
                }
                fields.put(p.getName(), Map.of("type", model(p.getWriteMethod().getGenericParameterTypes()[0], mode), "annotations", attrs));
            }
        } else {
            boolean output = "out".equals(mode);
            var bean = output ? JSON.getSerializationConfig().introspect(t) : JSON.getDeserializationConfig().introspect(t);
            for (BeanPropertyDefinition p : bean.findProperties()) {
                if (!(output ? p.couldSerialize() : p.couldDeserialize())) continue;
                var member = p.getPrimaryMember();
                if (member == null) continue;
                var attrs = new TreeMap<String, Object>();
                for (var a : member.getAllAnnotations().annotations()) attrs.putAll(annotations(new Annotation[]{a}));
                fields.put(p.getName(), Map.of("type", describe(p.getPrimaryType(), mode), "required", p.isRequired(), "annotations", attrs));
            }
        }
        stack.remove(stack.size() - 1);
        var schema = Map.of("fields", fields, "annotations", annotations(c.getAnnotations()));
        String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(schema)));
        schemas.put(key, schema);
        return Map.of("ref", key);
    }
}
