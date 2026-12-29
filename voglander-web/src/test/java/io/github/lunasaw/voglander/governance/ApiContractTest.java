package io.github.lunasaw.voglander.governance;

import static io.github.lunasaw.voglander.governance.ContractTypes.*;
import static org.junit.jupiter.api.Assertions.*;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.file.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.springframework.beans.BeanUtils;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;

class ApiContractTest {
    private final ContractTypes types = new ContractTypes();
    private final Map<String, Object> routes = new TreeMap<>();
    private final Map<String, Object> advice = new TreeMap<>();
    private final Map<String, Object> callbacks = new TreeMap<>();
    private final Map<String, Object> signals = new TreeMap<>();
    private final Map<String, Object> origins = new TreeMap<>();

    private static final class Mapping extends RequestMappingHandlerMapping {
        Map<Method, RequestMappingInfo> inspect(Class<?> c) {
            return MethodIntrospector.selectMethods(c,
                (MethodIntrospector.MetadataLookup<RequestMappingInfo>) method -> getMappingForMethod(method, c));
        }
    }

    private static final Set<String> BINDINGS = Set.of("PathVariable", "RequestParam", "CookieValue", "MatrixVariable",
        "RequestHeader", "RequestBody", "RequestPart", "RequestAttribute", "SessionAttribute", "ModelAttribute");

    private Map<String, Object> parameters(Method method) throws Exception {
        var result = new TreeMap<String, Object>();
        for (Parameter p : method.getParameters()) {
            Class<?> c = p.getType();
            if (c.getName().startsWith("jakarta.servlet.") || c == java.security.Principal.class
                    || c.getName().startsWith("org.springframework.validation.")) continue;
            String source = BeanUtils.isSimpleProperty(c) ? "RequestParam" : "ModelAttribute";
            var binding = new TreeMap<String, Object>();
            for (Annotation a : p.getAnnotations()) {
                if (!BINDINGS.contains(a.annotationType().getSimpleName())) continue;
                source = a.annotationType().getSimpleName();
                binding.putAll(AnnotationUtils.getAnnotationAttributes(a));
            }
            String name = (String)binding.getOrDefault("name", "");
            if (name.isEmpty()) name = (String)binding.getOrDefault("value", "");
            if (name.isEmpty() && !source.equals("RequestBody") && !source.equals("ModelAttribute")) {
                assertTrue(p.isNamePresent(), "Missing -parameters for " + method);
                name = p.getName();
            }
            var spec = new TreeMap<String, Object>();
            Object fallback = binding.getOrDefault("defaultValue", ValueConstants.DEFAULT_NONE);
            if (!ValueConstants.DEFAULT_NONE.equals(fallback)) spec.put("default", fallback);
            spec.put("required", Boolean.TRUE.equals(binding.get("required")) && !spec.containsKey("default") && c != Optional.class);
            spec.put("annotations", annotations(p.getAnnotations()));
            spec.put("type", types.model(p.getParameterizedType(), source.equals("ModelAttribute") ? "form" : "in"));
            String key = source + (name.isEmpty() ? "" : " " + name);
            assertNull(result.put(key, spec), () -> "Ambiguous binding " + key + " " + method);
        }
        return result;
    }

    private Map<String, Object> exceptions(Class<?> c) throws Exception {
        var result = new TreeMap<String, Object>();
        for (Method method : c.getDeclaredMethods()) {
            if (method.isSynthetic()) continue;
            var a = AnnotatedElementUtils.findMergedAnnotation(method, ExceptionHandler.class);
            if (a == null) continue;
            var names = new TreeSet<String>();
            for (Class<?> ex : a.value()) names.add(ex.getName());
            if (names.isEmpty()) for (Class<?> ex : method.getParameterTypes())
                if (Throwable.class.isAssignableFrom(ex)) names.add(ex.getName());
            var spec = Map.of("response", types.model(method.getGenericReturnType(), "out"),
                "annotations", annotations(method.getAnnotations()), "produces", a.produces());
            assertNull(result.put(names + Arrays.toString(a.produces()), spec));
        }
        return result;
    }

    private void inspect(Path module, ContractSignals facts) throws Exception {
        assertFalse(facts.unsupported, "API-01 unclassified external mapping: " + facts.name);
        if (facts.policy || facts.controller || facts.advice) {
            var hints = new TreeMap<String, Set<String>>();
            facts.methods.forEach((id, values) -> hints.computeIfAbsent(id.substring(0, id.indexOf('(')), k -> new TreeSet<>()).addAll(values));
            if (!hints.isEmpty()) signals.put(facts.name, hints);
        }
        if (!facts.controller && !facts.callback && !facts.advice) return;
        Class<?> c = Class.forName(facts.name, false, getClass().getClassLoader());
        if (Modifier.isAbstract(c.getModifiers())) return;
        if (facts.callback) {
            var entries = new TreeSet<String>();
            for (Method m : c.getDeclaredMethods()) if (!m.isSynthetic() && Modifier.isPublic(m.getModifiers()))
                entries.add(m.getName() + Type.getMethodDescriptor(m));
            if (!entries.isEmpty()) callbacks.put(c.getName(), entries);
        }
        if (facts.advice) advice.put(c.getName(), exceptions(c));
        if (!facts.controller) return;
        var handlers = exceptions(c);
        var ajax = new AjaxPayload(c);
        for (var entry : new Mapping().inspect(c).entrySet()) {
            Method method = entry.getKey();
            var info = entry.getValue();
            var spec = new TreeMap<String, Object>();
            spec.put("controllerAnnotations", annotations(c.getAnnotations()));
            spec.put("methodAnnotations", annotations(method.getAnnotations()));
            spec.put("consumes", info.getConsumesCondition().toString());
            spec.put("produces", info.getProducesCondition().toString());
            spec.put("headers", info.getHeadersCondition().toString());
            spec.put("params", info.getParamsCondition().toString());
            spec.put("parameters", parameters(method));
            var inferred = ajax.infer(method);
            if (inferred != null) {
                spec.put("response", types.model(JSON.getTypeFactory().constructParametricType(AjaxResult.class, inferred), "out"));
            } else {
                spec.put("response", types.model(method.getGenericReturnType(), "out"));
            }
            spec.put("errors", handlers);
            var methods = new TreeSet<String>();
            info.getMethodsCondition().getMethods().forEach(m -> methods.add(m.name()));
            if (methods.isEmpty()) methods.add("*");
            assertFalse(info.getPatternValues().isEmpty(), "empty mapping " + method);
            for (String path : info.getPatternValues()) for (String verb : methods) {
                String key = verb + " " + (path.isEmpty() ? "/" : path);
                if (!info.getParamsCondition().isEmpty() || !info.getHeadersCondition().isEmpty())
                    key += " " + info.getParamsCondition() + " " + info.getHeadersCondition();
                assertNull(routes.put(key, spec), "Ambiguous mapping " + key);
                origins.put(key, Map.of("module", module.getFileName().toString(), "controller", c.getName(),
                    "method", method.getName(), "inferredAjaxData", inferred != null, "signature", method.toGenericString()));
            }
        }
    }

    @Test void inventoryAndCompare() throws Exception {
        Path web = Path.of("").toAbsolutePath();
        Path output = web.resolve("target/api-contract.json");
        Files.deleteIfExists(output);
        try (var modules = Files.list(web.getParent())) {
            for (var module : modules.filter(m -> Files.isDirectory(m.resolve("src/main/java"))).sorted().toList()) {
                // embedded-zlm compiles web classes into target/embedded/classes. Inspect the
                // code loaded by this fork even if an older target/classes tree is present.
                Path classes = module.equals(web)
                    ? Path.of(io.github.lunasaw.voglander.web.ApplicationWeb.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI())
                    : module.resolve("target/classes");
                if (module.endsWith("voglander-test")) continue;
                try (var tree = Files.walk(classes)) {
                    var files = tree.filter(p -> p.toString().endsWith(".class")).sorted().toList();
                    assertFalse(files.isEmpty(), "API-01 missing classes in " + module);
                    for (Path file : files) inspect(module, new ContractSignals(file));
                }
            }
        }
        assertFalse(routes.isEmpty(), "API-01 empty scope");
        var codes = new TreeMap<String, Object>();
        for (var e : ServiceExceptionEnum.values()) codes.put(e.name(), List.of(e.getCode(), e.getMessage()));
        codes.put("AjaxResult", List.of(AjaxResult.success().get(AjaxResult.CODE_TAG), AjaxResult.warn("").get(AjaxResult.CODE_TAG),
            AjaxResult.error().get(AjaxResult.CODE_TAG)));
        var data = Map.of("format", 1, "routes", routes, "locations", origins, "schemas", types.schemas,
            "errors", codes, "advice", advice, "callbackCandidates", callbacks, "reviewSignals", signals,
            "eventPayload", Map.of("vision-detected", types.model(VisionPluginEventReader.Summary.class, "out")));
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), data);
        var cmd = new ProcessBuilder("python3", "-B", "scripts/governance/api/check.py", "diff");
        Process diff = cmd.directory(web.getParent().toFile()).redirectErrorStream(true).start();
        try (var text = diff.inputReader(java.nio.charset.StandardCharsets.UTF_8)) {
            text.lines().forEach(System.out::println);
        }
        assertEquals(0, diff.waitFor(),
            "[API-01] inspect candidate target/api-contract.json and docs/development/api-rules.md");
    }

    record LegacyDO(long id, String name) {}
    record NewVO(long id, String name) {}
    record ChangedVO(String id, String name) {}
    record RemovedVO(long id) {}
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @org.springframework.stereotype.Controller
    @ResponseBody
    @interface External {}
    @External
    static class OldController {
        @GetMapping("/a") AjaxResult<List<LegacyDO>> old(@RequestParam(defaultValue="50") int limit) { throw new AssertionError(); }
    }
    static class NewController {
        @GetMapping("/b") AjaxResult<List<NewVO>> renamed(@RequestParam(defaultValue="51") int limit) { throw new AssertionError(); }
    }

    @Test void shapeDoesNotDependOnJavaIdentity() throws Exception {
        var fixture = new ContractSignals(Path.of(OldController.class.getResource("ApiContractTest$OldController.class").toURI()));
        assertTrue(fixture.controller);
        var before = new Mapping().inspect(OldController.class).entrySet().iterator().next();
        var after = new Mapping().inspect(NewController.class).entrySet().iterator().next();
        assertEquals(types.model(before.getKey().getGenericReturnType(), "out"), types.model(after.getKey().getGenericReturnType(), "out"));
        assertNotEquals(before.getValue().getPatternValues(), after.getValue().getPatternValues());
        assertNotEquals(parameters(before.getKey()), parameters(after.getKey()));
        assertNotEquals(types.model(LegacyDO.class, "out"), types.model(ChangedVO.class, "out"));
        assertNotEquals(types.model(LegacyDO.class, "out"), types.model(RemovedVO.class, "out"));
    }

    @SuppressWarnings("rawtypes")
    static class EntityFixtures {
        org.springframework.http.ResponseEntity<AjaxResult> rawEntity() { throw new AssertionError(); }
        org.springframework.http.ResponseEntity<AjaxResult<Void>> voidEntity() { throw new AssertionError(); }
    }

    @Test void responseEntityAjaxResultResolutionIsOrderIndependent() throws Exception {
        var rawType = EntityFixtures.class.getDeclaredMethod("rawEntity").getGenericReturnType();
        var voidType = EntityFixtures.class.getDeclaredMethod("voidEntity").getGenericReturnType();
        var rawFirst = new ContractTypes();
        var rawA = rawFirst.model(rawType, "out");
        var voidA = rawFirst.model(voidType, "out");
        var voidFirst = new ContractTypes();
        var voidB = voidFirst.model(voidType, "out");
        var rawB = voidFirst.model(rawType, "out");
        var expectedRaw = Map.of("envelope", Map.of(AjaxResult.CODE_TAG, "int", AjaxResult.MSG_TAG, "string", AjaxResult.DATA_TAG, "dynamic"));
        var expectedVoid = Map.of("envelope", Map.of(AjaxResult.CODE_TAG, "int", AjaxResult.MSG_TAG, "string", AjaxResult.DATA_TAG, "java.lang.Void"));
        assertEquals(expectedRaw, rawA);
        assertEquals(expectedRaw, rawB);
        assertEquals(expectedVoid, voidA);
        assertEquals(expectedVoid, voidB);
    }
}
