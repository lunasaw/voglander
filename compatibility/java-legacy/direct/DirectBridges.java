import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import static org.objectweb.asm.Opcodes.*;

/**
 * Build-time binary adapter for clients compiled before the DTO migration.
 * A Java source overload cannot differ only by its return descriptor. Keep the DTO
 * entry point and emit an additional JVM bridge calling a separately typed adapter.
 * The standard reactor output is read-only. No runtime instrumentation is used.
 */
public final class DirectBridges {
    private static final String ROOT = "io/github/lunasaw/voglander/";
    private static final String MANAGERS = ROOT + "manager/manager/";
    private static final String WEB_CALLS = ROOT + "compat/ControllerCalls";
    private static final int BINARY = ACC_PUBLIC | ACC_SYNTHETIC;
    private final Map<String, ClassNode> owners = new LinkedHashMap<>();
    private final Path input;
    private final Path output;
    private int additions;

    private DirectBridges(Path input, Path output) {
        this.input = input;
        this.output = output;
    }

    private static ClassNode read(Path path) throws IOException {
        ClassNode node = new ClassNode();
        new ClassReader(Files.readAllBytes(path)).accept(node, 0);
        return node;
    }

    private static String module(String owner) {
        if (owner.startsWith(MANAGERS)) return "manager";
        if (owner.startsWith(ROOT + "web/api/") || owner.equals(WEB_CALLS)) return "web";
        throw new IllegalArgumentException(owner);
    }

    private static Path file(Path root, String owner) {
        return root.resolve(module(owner)).resolve(owner + ".class");
    }

    private ClassNode owner(String name) throws IOException {
        if (!owners.containsKey(name)) {
            ClassNode node = read(file(input, name));
            if (!node.name.equals(name)) throw new IllegalStateException(name);
            owners.put(name, node);
        }
        return owners.get(name);
    }

    private static void require(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what);
    }

    private static void loadArguments(MethodNode method) {
        method.visitVarInsn(ALOAD, 0);
        int slot = 1;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            method.visitVarInsn(arg.getOpcode(ILOAD), slot);
            slot += arg.getSize();
        }
    }

    private void add(ClassNode owner, MethodNode method) {
        String key = owner.name + "." + method.name + method.desc;
        require(owner.methods.stream().noneMatch(m -> m.name.equals(method.name)
            && m.desc.equals(method.desc)), "duplicate " + key);
        method.visitInsn(Type.getReturnType(method.desc).getOpcode(IRETURN));
        method.visitMaxs(0, 0);
        method.visitEnd();
        owner.methods.add(method);
        System.out.println("ABI " + key);
        additions++;
    }

    // Existing package-local queries keep their implementations and generic signatures.
    private void forwardLocal(String manager, String... names) throws IOException {
        ClassNode node = owner(MANAGERS + manager);
        for (String name : names) {
            List<MethodNode> found = node.methods.stream().filter(m -> m.name.equals(name)
                && (m.access & (ACC_PUBLIC | ACC_PROTECTED | ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC)) == 0).toList();
            require(found.size() == 1, manager + "." + name);
            MethodNode implementation = found.get(0);
            implementation.name = "local$" + name;
            MethodNode bridge = new MethodNode(BINARY, name, implementation.desc, implementation.signature,
                implementation.exceptions.toArray(String[]::new));
            loadArguments(bridge);
            bridge.visitMethodInsn(INVOKEVIRTUAL, node.name, implementation.name, implementation.desc, false);
            add(node, bridge);
        }
    }

    // Each non-private static adapter takes the current application bean as argument zero.
    private void adapt(String adapter) throws IOException {
        ClassNode methods = read(file(output, adapter));
        for (MethodNode target : methods.methods) {
            if ((target.access & (ACC_PRIVATE | ACC_STATIC)) != ACC_STATIC || target.name.equals("positions")) continue;
            Type[] args = Type.getArgumentTypes(target.desc);
            ClassNode receiver = owner(args[0].getInternalName());
            require(module(receiver.name).equals(module(adapter)), target.name);
            String prefix = "(" + args[0].getDescriptor();
            String desc = "(" + target.desc.substring(prefix.length());
            String signature = target.signature;
            if (signature != null) {
                require(signature.startsWith(prefix), target.name);
                signature = "(" + signature.substring(prefix.length());
            }
            if (receiver.name.equals(MANAGERS + "UserManager") && target.name.equals("getUserMenus")) {
                // Both historical element types erase to List. This distribution targets MenuDO.
                // The application's MenuManager calls the explicitly typed DTO method in both builds.
                require(receiver.methods.stream().anyMatch(m -> m.name.equals("getUserMenuDTOs")
                    && m.desc.equals(desc)), "missing DTO entry");
                require(receiver.methods.removeIf(m -> m.name.equals(target.name) && m.desc.equals(desc)
                    && m.signature != null && m.signature.contains("/MenuDTO;")), "menu contract changed");
            }
            MethodNode bridge = new MethodNode(BINARY, target.name, desc, signature, null);
            loadArguments(bridge);
            bridge.visitMethodInsn(INVOKESTATIC, adapter, target.name, target.desc, false);
            add(receiver, bridge);
        }
    }

    private void mapConstructor() throws IOException {
        ClassNode node = owner(ROOT + "web/api/device/map/DeviceMapController");
        List<MethodNode> constructors = node.methods.stream().filter(m -> m.name.equals("<init>")).toList();
        require(constructors.size() == 1, node.name);
        MethodNode current = constructors.get(0);
        Type[] params = Type.getArgumentTypes(current.desc);
        require(params.length == 7 && params[1].equals(Type.getObjectType(MANAGERS + "DevicePositionQueryManager"))
            && current.visibleAnnotations != null && current.visibleAnnotations.stream()
                .anyMatch(a -> a.desc.equals("Lorg/springframework/beans/factory/annotation/Autowired;")),
            "unexpected Spring constructor");
        Type jdbc = Type.getObjectType("org/springframework/jdbc/core/JdbcTemplate");
        String factory = Type.getMethodDescriptor(params[1], jdbc);
        params[1] = jdbc;
        require(Arrays.stream(params).allMatch(t -> t.getSort() == Type.OBJECT), node.name);
        MethodNode old = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "<init>",
            Type.getMethodDescriptor(Type.VOID_TYPE, params), null, null);
        old.visitVarInsn(ALOAD, 0);
        for (int i = 0; i < params.length; i++) {
            old.visitVarInsn(ALOAD, i + 1);
            if (i == 1) old.visitMethodInsn(INVOKESTATIC, WEB_CALLS, "positions", factory, false);
        }
        old.visitMethodInsn(INVOKESPECIAL, node.name, "<init>", current.desc, false);
        add(node, old);
    }

    private void assemble() throws IOException {
        forwardLocal("DeviceChannelManager", "getByDeviceId", "getDeviceChannelDTOByEntity",
            "listDeviceChannelDTO", "pageQuery");
        forwardLocal("DeviceConfigManager", "getByKey");
        forwardLocal("DeviceManager", "list");
        forwardLocal("MediaNodeManager", "getById", "getByServerId");
        adapt(MANAGERS + "ManagerCalls");
        adapt(WEB_CALLS);
        mapConstructor();
        require(owners.size() == 8 && additions == 27, "unexpected ABI inputs");
        for (ClassNode owner : owners.values()) {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            owner.accept(writer);
            Path path = file(output, owner.name);
            Files.createDirectories(path.getParent());
            Files.write(path, writer.toByteArray());
        }
    }

    public static void main(String[] args) throws IOException {
        new DirectBridges(Path.of(args[0]), Path.of(args[1])).assemble();
    }
}
