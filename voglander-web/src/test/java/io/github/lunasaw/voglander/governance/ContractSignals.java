package io.github.lunasaw.voglander.governance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.objectweb.asm.*;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ControllerAdvice;

/** Collect literals and actual call sites separately from declared MVC contracts.
 * These are review signals, never proof of branch reachability, access control or emitted frames. */
final class ContractSignals extends ClassVisitor {
    final Map<String, Set<String>> methods = new TreeMap<>();
    final String name;
    final boolean policy;
    boolean controller;
    boolean callback;
    boolean advice;
    boolean unsupported;

    ContractSignals(Path path) throws IOException {
        super(Opcodes.ASM9);
        var reader = new ClassReader(Files.readAllBytes(path));
        name = reader.getClassName().replace('/', '.');
        policy = name.endsWith(".ResourcesConfig") || name.endsWith(".JwtAuthInterceptor")
            || name.endsWith(".GlobalExceptionHandler") || name.endsWith(".AjaxResult")
            || name.endsWith(".VisionPluginEventCore") || name.endsWith(".TianyanStreams")
            || name.endsWith(".LocalSseEventBus") || name.endsWith(".RedisBackedSseEventBus");
        callback = name.contains(".gb28181.") && (Arrays.stream(reader.getInterfaces())
            .anyMatch(i -> i.endsWith("Listener") || i.endsWith("BusinessNotifier") || i.endsWith("ResponseHandler"))
            || String.valueOf(reader.getSuperName()).contains("RequestProcessor"));
        if (Arrays.stream(reader.getInterfaces()).anyMatch(i -> i.endsWith("/WebSocketConfigurer"))) unsupported = true;
        reader.accept(this, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    }

    @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
        if (!visible) return null;
        try {
            var annotation = Class.forName(Type.getType(desc).getClassName(), false, getClass().getClassLoader());
            controller |= annotation == Controller.class || AnnotatedElementUtils.hasAnnotation(annotation, Controller.class);
            advice |= annotation == ControllerAdvice.class || AnnotatedElementUtils.hasAnnotation(annotation, ControllerAdvice.class);
        } catch (ClassNotFoundException missing) {
            throw new IllegalStateException("API-01 cannot inspect " + desc + " on " + name, missing);
        }
        unsupported |= desc.endsWith("/ServerEndpoint;") || desc.endsWith("/WebServlet;");
        return null;
    }

    @Override public MethodVisitor visitMethod(int access, String method, String descriptor, String signature, String[] exceptions) {
        return new MethodVisitor(Opcodes.ASM9) {
            private void add(String signal) {
                methods.computeIfAbsent(method + descriptor, k -> new TreeSet<>()).add(signal);
            }
            @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                if (desc.endsWith("/MessageMapping;")) unsupported = true;
                if (desc.endsWith("/EventListener;") && name.contains(".gb28181.")) callback = true;
                return null;
            }
            @Override public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                if (owner.endsWith("/HttpStatus") || owner.endsWith("/ServiceExceptionEnum")) add(field);
            }
            @Override public void visitLdcInsn(Object value) {
                if (!(value instanceof String s)) return;
                if (s.matches("[A-Za-z]+(:[A-Za-z]+){2,}") || s.contains("event:") || s.contains("retry:")
                        || s.equals("Authorization") || s.equals("Last-Event-ID") || s.startsWith("text/event-stream")
                        || s.equals("Content-Disposition") || s.equals("Content-Range")
                        || policy && s.startsWith("/")) add(s);
            }
            @Override public void visitIntInsn(int opcode, int operand) {
                if (opcode == Opcodes.SIPUSH && operand >= 200 && operand <= 599) add("possible status " + operand);
            }
            @Override public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean itf) {
                if (owner.contains("RouterFunctions")) unsupported = true;
                if (owner.endsWith("/AuthenticatedUserResolver") || owner.endsWith("/ImageActorResolver")
                        || owner.endsWith("/AuthService") || owner.endsWith("/SseEmitter")
                        || owner.endsWith("/ResponseEntity") || owner.endsWith("/HttpServletResponse"))
                    add(owner.substring(owner.lastIndexOf('/') + 1) + "." + called);
            }
        };
    }
}
