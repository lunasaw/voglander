package io.github.lunasaw.voglander.governance;

import com.fasterxml.jackson.databind.JavaType;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.lang.reflect.Method;
import java.util.*;
import java.util.regex.Pattern;

import static org.objectweb.asm.Opcodes.ALOAD;

/** For erased AjaxResult, only infer an immediately loaded, unambiguous local variable.
 * Never substitute a Swagger example or guess the type of arbitrary stack expressions. */
final class AjaxPayload {
    private static final Pattern SINGLE_ARGUMENT = Pattern.compile("L([^;<]+)<L([^;<]+);>;");
    private final Map<String, MethodNode> methods = new HashMap<>();

    AjaxPayload(Class<?> controller) throws Exception {
        var node = new ClassNode();
        try (var stream = controller.getResourceAsStream("/" + Type.getInternalName(controller) + ".class")) {
            new ClassReader(stream).accept(node, ClassReader.SKIP_FRAMES);
        }
        node.methods.forEach(m -> methods.put(m.name + m.desc, m));
    }

    JavaType infer(Method method) throws Exception {
        if (method.getGenericReturnType() != AjaxResult.class) return null;
        var node = methods.get(method.getName() + Type.getMethodDescriptor(method));
        if (node == null || node.localVariables == null) return null;
        Set<JavaType> shapes = new HashSet<>();
        for (var insn : node.instructions) {
            if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(Type.getInternalName(AjaxResult.class))
                    || !call.name.equals("success") || !call.desc.startsWith("(Ljava/lang/Object;)")) continue;
            if (!(call.getPrevious() instanceof VarInsnNode load) || load.getOpcode() != ALOAD) return null;
            int position = node.instructions.indexOf(load);
            for (var local : node.localVariables) {
                if (local.index != load.var || node.instructions.indexOf(local.start) > position
                        || node.instructions.indexOf(local.end) <= position) continue;
                String type = Type.getType(local.desc).getClassName();
                if (local.signature != null) {
                    var matcher = SINGLE_ARGUMENT.matcher(local.signature);
                    if (!matcher.matches()) return null;
                    type = type + "<" + matcher.group(2).replace('/', '.') + ">";
                }
                shapes.add(ContractTypes.JSON.getTypeFactory().constructFromCanonical(type));
            }
        }
        return shapes.size() == 1 ? shapes.iterator().next() : null;
    }
}
