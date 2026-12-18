package io.github.lunasaw.voglander.architecture;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static org.objectweb.asm.Opcodes.*;

/** Uses the reactor's actual output directories for ownership, never package order. */
final class BoundaryScan {
    static final List<String> MODULES = List.of("common", "client", "repository", "manager", "integration", "service", "web");
    static final String ROOT = "io/github/lunasaw/voglander/";
    static final String MP = "com/baomidou/mybatisplus/";
    static final String HANDLER = ROOT + "service/live/protocol/MediaProtocolHandler";
    static final String LOCK = ROOT + "repository/cache/redis/RedisLockUtil";
    static final String JDBC = "org/springframework/jdbc/core/JdbcOperations";
    static final String JDBC_TEMPLATE = "org/springframework/jdbc/core/JdbcTemplate";
    private final Map<String, ClassNode> types = new HashMap<>();
    private final Map<String, String> modules = new HashMap<>();
    final Map<String, Map<String, Object>> findings = new TreeMap<>();
    final Set<String> reviews = new TreeSet<>();
    private ClassNode owner;
    private String module;
    private String member;

    void add(String sourceModule, ClassNode node) {
        if (types.put(node.name, node) != null) throw new IllegalArgumentException("ARC-01 duplicate " + node.name);
        modules.put(node.name, sourceModule);
    }

    private boolean subtype(String type, String parent) {
        if (type == null) return false;
        if (type.equals(parent)) return true;
        ClassNode node = types.get(type);
        return node != null && (subtype(node.superName, parent)
            || node.interfaces.stream().anyMatch(i -> subtype(i, parent)));
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void record(String rule, String kind, String target, String expression) {
        String location = "voglander-" + module + "/src/main/java/"
            + owner.name.substring(0, owner.name.lastIndexOf('/') + 1) + owner.sourceFile;
        Map<String, Object> row = new TreeMap<>();
        row.put("rule", rule + "-01");
        row.put("module", "voglander-" + module);
        row.put("file", location);
        row.put("class", owner.name.replace('/', '.'));
        row.put("member", member);
        row.put("kind", kind);
        row.put("target", target);
        row.put("expression", digest(expression));
        String key = digest(row.toString());
        row.put("fingerprint", key);
        findings.computeIfAbsent(key, ignored -> row).merge("count", 1, (a, b) -> (int) a + (int) b);
    }

    private static List<String> references(String signature) {
        List<String> names = new ArrayList<>();
        new SignatureReader(signature).accept(new SignatureVisitor(ASM9) {
            @Override public void visitClassType(String name) { names.add(name); }
        });
        return names;
    }

    private void direction(String type) {
        String target = modules.get(type);
        if (target != null && MODULES.indexOf(target) > MODULES.indexOf(module)) {
            record("ARC", "reverse dependency", type, target);
        }
    }

    private boolean wrapper(String type) {
        return type.startsWith(MP + "core/conditions/") && type.endsWith("Wrapper")
            || subtype(type, MP + "core/conditions/Wrapper");
    }

    private boolean entity(String type) {
        ClassNode node = types.get(type);
        return type.startsWith(ROOT + "repository/entity/") && type.endsWith("DO")
            || node != null && node.visibleAnnotations != null && node.visibleAnnotations.stream()
                .anyMatch(a -> a.desc.equals("L" + MP + "annotation/TableName;"));
    }

    private boolean persistence(String type) {
        return subtype(type, MP + "extension/service/IService")
            || subtype(type, MP + "extension/repository/IRepository")
            || subtype(type, MP + "core/mapper/BaseMapper")
            || type.startsWith(ROOT + "repository/mapper/") || entity(type) || wrapper(type);
    }

    private boolean outside() {
        return !module.equals("repository") && !module.equals("manager");
    }

    private void signature(String rule, String type, String chain, Set<String> visiting) {
        if (persistence(type)) {
            record(rule, "public persistence type", type, chain);
            return;
        }
        ClassNode nested = types.get(type);
        if (nested == null || !visiting.add(type)) return;
        if (nested.signature != null) {
            for (String ref : references(nested.signature)) signature(rule, ref, chain + "/" + type, visiting);
        } else if (nested.superName != null) signature(rule, nested.superName, chain + "/" + type, visiting);
        for (FieldNode field : nested.fields) {
            if ((field.access & (ACC_STATIC | ACC_SYNTHETIC)) != 0) continue;
            for (String ref : references(field.signature == null ? field.desc : field.signature)) {
                signature(rule, ref, chain + "/" + type + "." + field.name, visiting);
            }
        }
        visiting.remove(type);
    }

    void inspect() {
        if (types.isEmpty()) throw new IllegalStateException("ARC-01 empty scan");
        for (ClassNode node : types.values()) {
            owner = node;
            module = modules.get(node.name);
            member = "<class>";
            direction(node.superName);
            node.interfaces.forEach(this::direction);
            if (node.signature != null) references(node.signature).forEach(this::direction);
            for (FieldNode field : node.fields) {
                member = field.name + ":" + field.desc;
                for (String type : references(field.signature == null ? field.desc : field.signature)) {
                    direction(type);
                    if (outside() && persistence(type)) {
                        record(module.equals("service") ? "SVC" : "ORM", "persistence field", type, member);
                    }
                }
            }
            for (MethodNode method : node.methods) inspect(method);
        }
    }

    private boolean mapped(List<AnnotationNode> annotations, Set<String> visited) {
        if (annotations == null) return false;
        for (AnnotationNode annotation : annotations) {
            if (!visited.add(annotation.desc)) continue;
            if (annotation.desc.startsWith("Lorg/springframework/web/bind/annotation/")
                && annotation.desc.endsWith("Mapping;")) return true;
            ClassNode meta = types.get(Type.getType(annotation.desc).getInternalName());
            if (meta != null && mapped(meta.visibleAnnotations, visited)) return true;
        }
        return false;
    }

    private void inspect(MethodNode method) {
        // javac emits another copy of serializable method references in this deserializer.
        if ((method.access & ACC_SYNTHETIC) != 0 && method.name.equals("$deserializeLambda$")) return;
        member = method.name + method.desc;
        String descriptor = method.signature == null ? method.desc : method.signature;
        boolean mapped = mapped(method.visibleAnnotations, new HashSet<>());
        boolean business = module.equals("manager") && (owner.name.endsWith("Manager")
            || owner.name.startsWith(ROOT + "manager/manager/")) && (method.access & ACC_PUBLIC) != 0
            && !method.name.startsWith("<") && (method.access & (ACC_BRIDGE | ACC_SYNTHETIC)) == 0;
        for (String type : references(descriptor)) {
            direction(type);
            if (mapped || business) signature(mapped ? "WEB" : "MGR", type, descriptor, new HashSet<>());
        }

        // A statement-local instruction prefix distinguishes e.g. two different SQL literals.
        // Labels, frames and debug line numbers never enter the fingerprint.
        StringBuilder expression = new StringBuilder();
        for (AbstractInsnNode insn : method.instructions) {
            int op = insn.getOpcode();
            if (op < 0) continue;
            expression.append('|').append(op).append(':');
            if (insn instanceof LdcInsnNode c) {
                expression.append(c.cst);
                if (c.cst instanceof Type t) direction(t.getInternalName());
            } else if (insn instanceof IntInsnNode i) expression.append(i.operand);
            else if (insn instanceof TypeInsnNode t) {
                expression.append(t.desc);
                direction(t.desc);
                if (op == INSTANCEOF && !HANDLER.equals(t.desc) && subtype(t.desc, HANDLER)
                    && (types.get(t.desc).access & ACC_INTERFACE) == 0) {
                    record("SPI", "concrete media handler", t.desc, expression.toString());
                }
            } else if (insn instanceof FieldInsnNode f) {
                direction(f.owner);
                expression.append(f.owner).append('.').append(f.name);
            } else if (insn instanceof MethodInsnNode call) {
                call(call.owner, call.name, call.desc, expression.toString());
                expression.append(call.owner).append('.').append(call.name).append(call.desc);
                if (Type.getReturnType(call.desc).equals(Type.VOID_TYPE)) expression.setLength(0);
            } else if (insn instanceof InvokeDynamicInsnNode dynamic) {
                for (Object arg : dynamic.bsmArgs) {
                    if (arg instanceof Handle h) call(h.getOwner(), h.getName(), h.getDesc(), expression.toString());
                    expression.append(arg);
                }
            }
            if (op == POP || op == POP2 || op == PUTFIELD || op == PUTSTATIC || insn instanceof JumpInsnNode
                || (op >= ISTORE && op <= ASTORE) || (op >= IRETURN && op <= RETURN)) expression.setLength(0);
        }
    }

    private void call(String type, String name, String desc, String expression) {
        direction(type);
        references(desc).forEach(this::direction);
        String target = type + "." + name + desc;
        ClassNode declaration = types.get(type);
        if (declaration != null && declaration.methods.stream().anyMatch(m ->
            m.name.equals(name) && m.desc.equals(desc) && (m.access & ACC_DEPRECATED) != 0)) {
            reviews.add("CODE-01 " + owner.name + "#" + member + " deprecated " + target);
        }
        if (module.equals("manager") && owner.name.endsWith("Manager")
            && (subtype(type, MP + "extension/service/IService") || subtype(type, MP + "core/mapper/BaseMapper"))
            && Set.of("save", "update", "updateById", "remove", "removeById", "insert", "delete").contains(name)) {
            reviews.add("MGR-01 " + owner.name + "#" + member + " review template and eviction " + target);
        }
        if (!module.equals("repository")) {
            boolean sql = (subtype(type, JDBC_TEMPLATE) || subtype(type, JDBC)
                || type.startsWith("org/springframework/jdbc/core/namedparam/") || type.startsWith("java/sql/"))
                && (name.startsWith("query") || name.startsWith("execute") || name.startsWith("update")
                    || name.startsWith("batchUpdate") || name.startsWith("prepare"));
            if (type.equals("org/springframework/jdbc/core/simple/JdbcClient$StatementSpec")
                && (name.equals("update") || name.equals("query"))) sql = true;
            if (Set.of("org/apache/ibatis/session/SqlSession", "org/mybatis/spring/SqlSessionTemplate",
                    "org/apache/ibatis/session/defaults/DefaultSqlSession").contains(type)
                && (name.startsWith("select") || Set.of("insert", "update", "delete").contains(name))) sql = true;
            if (sql) record("ORM", "SQL outside repository", target, expression);
        }
        if (outside() && (persistence(type) || type.equals(MP + "core/toolkit/Wrappers"))) {
            record(module.equals("service") ? "SVC" : "ORM", "direct persistence call", target, expression);
        }
        if ((wrapper(type) && name.equals("<init>") || type.equals(MP + "core/toolkit/Wrappers"))
            && desc.startsWith("(Ljava/lang/Object;)")) {
            record("ORM", "implicit entity predicate", target, expression);
        }
        if ((type.startsWith("com/fasterxml/jackson/") || type.startsWith("com/google/gson/"))
            && (name.equals("<init>") || name.startsWith("read") || name.startsWith("write")
            || name.equals("builder") && type.endsWith("Mapper")
            || name.equals("fromJson") || name.equals("toJson") || name.equals("convertValue")
            || name.equals("treeToValue") || name.equals("valueToTree") || name.startsWith("createParser"))) {
            record("MODEL", "alternate codec", target, expression);
        }
        if (type.endsWith("/DeviceChannelDTO") && Set.of("convertDO", "convertDTO").contains(name)) {
            record("MODEL", "deprecated conversion", target, expression);
        }
        if (type.equals(LOCK) && (name.equals("unLock") || name.equals("unLocks")) && Type.getArgumentTypes(desc).length == 1) {
            record("LOCK", "unlock without token", target, expression);
        }
    }
}
