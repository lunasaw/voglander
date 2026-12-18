import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import javax.tools.*;

/** Parse only, with no class loading, annotation processing or application startup. */
class Facts extends TreeScanner<Void, Void> {
    String file, owner, member = "<init>";
    MethodTree method;
    boolean test;
    private static final Map<String,List<String>> bodies = new TreeMap<>();
    static String simple(Object type) {
        String name = String.valueOf(type);
        return name.substring(name.lastIndexOf('.') + 1);
    }
    void emit(String rule, String kind, Tree expression) {
        String source = expression.toString().replace("\n", "\\n").replace("\t", "\\t");
        System.out.println(String.join("\t", rule, file, owner, member, kind, source));
    }
    @Override public Void visitClass(ClassTree tree, Void v) {
        String prev = owner;
        owner += "." + tree.getSimpleName();
        if (!test && tree.getSimpleName().contentEquals("LabMediaPushService")) {
            boolean safe = false;
            for (AnnotationTree a : tree.getModifiers().getAnnotations()) {
                if (!simple(a.getAnnotationType()).equals("ConditionalOnProperty")) continue;
                Map<String,String> props = new HashMap<>();
                for (ExpressionTree e : a.getArguments()) {
                    if (e instanceof AssignmentTree x) props.put(x.getVariable().toString(), x.getExpression().toString());
                }
                safe = "\"voglander.protocol-lab.enabled\"".equals(props.get("name"))
                    && "\"true\"".equals(props.get("havingValue"))
                    && "false".equals(props.getOrDefault("matchIfMissing", "false"));
            }
            if (!safe) emit("CFG-01", "lab switch", tree.getModifiers());
        }
        super.visitClass(tree, v);
        owner = prev;
        return null;
    }
    @Override public Void visitMethod(MethodTree tree, Void v) {
        String prev = member;
        MethodTree outer = method;
        method = tree;
        member = tree.getName() + tree.getParameters().stream()
            .map(p -> String.valueOf(p.getType())).collect(Collectors.joining(",", "(", ")"));
        if (!test && tree.getBody() != null && tree.getBody().getStatements().size() >= 8) {
            String body = tree.getBody().toString();
            if (body.length() >= 300) {
                bodies.computeIfAbsent(body, ignored -> new ArrayList<>())
                    .add(String.join("\t", "CODE-01", file, owner, member, "duplicate body review"));
            }
        }
        if (test && !file.endsWith("Test.java")) {
            for (AnnotationTree a : tree.getModifiers().getAnnotations()) {
                if (Set.of("Test", "ParameterizedTest", "TestFactory", "RepeatedTest").contains(simple(a.getAnnotationType())))
                    emit("TEST-01", "test filename", a);
            }
        }
        super.visitMethod(tree, v);
        member = prev;
        method = outer;
        return null;
    }
    @Override public Void visitNewClass(NewClassTree tree, Void v) {
        if (!test && simple(tree.getIdentifier()).equals("Thread")) emit("ASYNC-01", "raw thread review", tree);
        return super.visitNewClass(tree, v);
    }
    @Override public Void visitCatch(CatchTree tree, Void v) {
        if (!test && tree.getParameter().getType().toString().contains("InterruptedException"))
            emit("ASYNC-01", "interruption review", tree.getParameter());
        return super.visitCatch(tree, v);
    }
    static ExpressionTree unwrap(ExpressionTree expression) {
        while (expression instanceof ParenthesizedTree bracket) expression = bracket.getExpression();
        return expression;
    }
    @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void v) {
        String call = tree.getMethodSelect().toString(), name = simple(call);
        var args = tree.getArguments();
        String arg = args.isEmpty() ? "" : unwrap(args.get(0)).toString();
        if (test) {
            if ((name.equals("assertTrue") && arg.equals("true"))
                || (name.equals("assertFalse") && arg.equals("false"))
                || (Set.of("assertEquals","assertSame").contains(name) && args.size() >= 2
                    && (unwrap(args.get(0)) instanceof IdentifierTree
                        || name.equals("assertEquals") && unwrap(args.get(0)) instanceof LiteralTree)
                    && arg.equals(unwrap(args.get(1)).toString())))
                emit("TEST-01", "constant assertion", tree);
        } else {
            if (call.endsWith(".startsWith") && arg.equals("\"onvif-\""))
                emit("SPI-01", "onvif- prefix", tree);
            if (call.endsWith("AjaxResult.error") && method != null) {
                for (VariableTree p : method.getParameters()) {
                    if (Set.of("Exception","RuntimeException","Throwable").contains(simple(p.getType()))
                        && args.stream().anyMatch(a -> a.toString().equals(p.getName() + ".getMessage()")))
                        emit("ERR-01", "raw exception", tree);
                }
            }
            if (call.matches("(java[.]util[.]concurrent[.])?Executors[.]new(Cached|Fixed)ThreadPool"))
                emit("ASYNC-01", "executor review", tree);
            if (Set.of("delete","remove").contains(name) && arg.equals("null")
                && call.matches(".*(Service|service|Mapper|mapper)[.].*"))
                emit("TX-01", "null predicate", tree);
        }
        return super.visitMethodInvocation(tree, v);
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, java.nio.charset.StandardCharsets.UTF_8)) {
            var files = System.in.readAllBytes();
            List<Path> paths = Arrays.stream(new String(files, java.nio.charset.StandardCharsets.UTF_8).split("\0"))
                    .map(root::resolve).toList();
            var task = (JavacTask) compiler.getTask(null, fm, diagnostics, List.of("-proc:none", "--release", "17"),
                    null, fm.getJavaFileObjectsFromPaths(paths));
            int seen = 0;
            for (var unit : task.parse()) {
                var scan = new Facts();
                scan.file = root.relativize(Path.of(unit.getSourceFile().toUri())).toString();
                scan.test = scan.file.contains("/src/test/");
                scan.owner = String.valueOf(unit.getPackageName());
                if (!scan.owner.startsWith("io.github.lunasaw.voglander.")
                    && !scan.owner.equals("io.github.lunasaw.voglander"))
                    scan.emit("CODE-01", "package", unit.getPackageName() == null ? unit : unit.getPackageName());
                if (scan.test) {
                    for (ImportTree i : unit.getImports()) {
                        if (i.getQualifiedIdentifier().toString().equals("org.junit.Test"))
                            scan.emit("TEST-01", "JUnit 4", i);
                    }
                }
                scan.scan(unit, null);
                seen++;
            }
            for (var d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) throw new IllegalArgumentException(d.toString());
            }
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            bodies.forEach((body, locations) -> {
                if (locations.size() < 2) return;
                var hash = HexFormat.of().formatHex(digest.digest(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                for (String location : locations) System.out.println(location + "\t" + hash);
            });
            if (seen == 0 || seen != paths.size()) throw new IllegalStateException("incomplete AST scan");
        }
    }
}
