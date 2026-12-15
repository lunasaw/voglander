import java.io.File;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** The candidate is on the ordinary class path. Only reference metadata comes from the old release. */
public final class VerifyApi {
    private static final List<String> OWNERS = List.of(
        "manager.manager.DeviceManager", "manager.manager.DeviceChannelManager",
        "manager.manager.DeviceConfigManager", "manager.manager.MediaNodeManager",
        "manager.manager.UserManager", "web.api.device.DeviceController",
        "web.api.device.map.DeviceMapController", "web.api.medianode.MediaNodeController",
        "intergration.wrapper.gb28181.talk.GbTalkService");

    private static String signature(Executable member) {
        String result = member instanceof Method method ? method.getGenericReturnType().getTypeName() : "void";
        return result + Arrays.toString(member.getGenericParameterTypes())
            + Arrays.toString(member.getGenericExceptionTypes());
    }

    private static void verify(Class<?> owner, Executable original) throws ReflectiveOperationException {
        var lookup = MethodHandles.publicLookup();
        var old = original instanceof Method m ? m : null;
        var descriptor = MethodType.methodType(old == null ? void.class : old.getReturnType(),
            original.getParameterTypes()).descriptorString();
        var type = MethodType.fromMethodDescriptorString(descriptor, owner.getClassLoader());
        Executable current;
        if (old == null) {
            lookup.findConstructor(owner, type);
            current = owner.getConstructor(type.parameterArray());
        } else {
            String name = old.getName();
            if (Modifier.isStatic(old.getModifiers())) lookup.findStatic(owner, name, type);
            else lookup.findVirtual(owner, name, type);
            current = Arrays.stream(owner.getMethods()).filter(m -> m.getName().equals(name)
                && m.getReturnType() == type.returnType() && Arrays.equals(m.getParameterTypes(), type.parameterArray()))
                .findFirst().orElseThrow(() -> new NoSuchMethodException(old.toString()));
        }
        if (!signature(original).equals(signature(current))) {
            throw new AssertionError(original.toGenericString() + " -> " + current.toGenericString());
        }
        System.out.println("OK " + owner.getName() + "#" + (old == null ? "<init>" : old.getName()) + descriptor);
    }

    public static void main(String[] args) throws Exception {
        String[] files = args[0].split(Pattern.quote(File.pathSeparator));
        URL[] urls = new URL[files.length];
        for (int i = 0; i < files.length; i++) urls[i] = Path.of(files[i]).toUri().toURL();
        int checked = 0;
        try (var reference = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            for (String suffix : OWNERS) {
                String name = "io.github.lunasaw.voglander." + suffix;
                var old = reference.loadClass(name);
                var current = Class.forName(name, false, VerifyApi.class.getClassLoader());
                for (Constructor<?> ctor : old.getConstructors()) {
                    verify(current, ctor);
                    checked++;
                }
                for (Method method : old.getDeclaredMethods()) {
                    if (!Modifier.isPublic(method.getModifiers()) || method.isSynthetic()) continue;
                    verify(current, method);
                    checked++;
                }
            }
        }
        if (checked != 145) throw new AssertionError("unexpected reference public member count " + checked);
        System.out.println("Verified " + checked + " declarations on " + OWNERS.size() + " types");
    }
}
