package dev.mcloader.compat.aw;

import java.io.StringReader;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 无依赖自测。不用 JUnit：这个模块要在没有 Gradle/NeoForge 依赖的环境里也能跑。
 *
 * <p>覆盖：解析、v1/v2 语义约束、四种访问位修改、幂等性、transitive 的层次反查、
 * 命名空间拒绝、描述符不匹配。
 */
public final class SelfTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        parsing();
        accessFlags();
        transitive();
        namespaceGate();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------ 解析

    private static void parsing() throws Exception {
        var text = """
                accessWidener v2 official

                # 注释与空行都要能跳过
                accessible class test/Target
                accessible method test/Target run (I)V
                accessible field test/Target value I
                extendable class test/Target
                extendable method test/Target hook ()V
                mutable field test/Target cache Ljava/util/Map;
                transitive-accessible class test/Base
                """;
        var file = AccessWidenerParser.parse("test.aw", new StringReader(text));
        check("v2 header parsed", file.version() == 2 && "official".equals(file.namespace()));
        check("7 entries", file.entries().size() == 7);

        var first = file.entries().get(0);
        check("class entry shape",
                first.kind() == AccessWidenerEntry.Kind.CLASS
                        && "test/Target".equals(first.owner())
                        && first.name().isEmpty()
                        && first.descriptor().isEmpty());

        var method = file.entries().get(1);
        check("method entry shape",
                method.kind() == AccessWidenerEntry.Kind.METHOD
                        && "run".equals(method.name())
                        && "(I)V".equals(method.descriptor()));

        check("transitive flag", file.entries().get(6).transitive());
        check("display()", "transitive-accessible class test/Base".equals(file.entries().get(6).display()));

        // v1 不允许 extendable / mutable / transitive-
        expectFailure("v1 rejects extendable", "accessWidener v1 official\nextendable class a/B\n");
        expectFailure("v1 rejects transitive", "accessWidener v1 official\ntransitive-accessible class a/B\n");
        expectFailure("missing header", "accessible class a/B\n");
        expectFailure("bad version", "accessWidener v9 official\n");
        expectFailure("extendable on field", "accessWidener v2 official\nextendable field a/B f I\n");
        expectFailure("mutable on method", "accessWidener v2 official\nmutable method a/B m ()V\n");
        expectFailure("short method entry", "accessWidener v2 official\naccessible method a/B m\n");
    }

    // ------------------------------------------------------------ 访问位

    private static void accessFlags() throws Exception {
        var aw = """
                accessWidener v2 official
                accessible field test/Target value I
                mutable field test/Target cache Ljava/util/Map;
                extendable class test/Target
                accessible method test/Target run ()V
                extendable method test/Target hook ()V
                """;
        var engine = engine(aw, Map.of());

        var node = new ClassNode();
        node.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL;
        node.name = "test/Target";
        node.superName = "java/lang/Object";
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, "value", "I", null, null));
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "cache", "Ljava/util/Map;", null, null));
        node.methods.add(method(Opcodes.ACC_PRIVATE, "run", "()V"));
        node.methods.add(method(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "hook", "()V"));
        node.methods.add(method(Opcodes.ACC_PROTECTED | Opcodes.ACC_FINAL, "hook2", "()V"));

        check("handles direct target", engine.handles(Type.getObjectType("test/Target")));
        check("first pass changes", engine.transform(node, Type.getObjectType("test/Target"), null));

        var value = field(node, "value");
        check("accessible field -> public, private cleared",
                (value.access & Opcodes.ACC_PUBLIC) != 0 && (value.access & Opcodes.ACC_PRIVATE) == 0);

        var cache = field(node, "cache");
        check("mutable field -> final cleared",
                (cache.access & Opcodes.ACC_FINAL) == 0 && (cache.access & Opcodes.ACC_PRIVATE) != 0);

        check("extendable class -> public and not final",
                (node.access & Opcodes.ACC_PUBLIC) != 0 && (node.access & Opcodes.ACC_FINAL) == 0);

        var run = method(node, "run");
        check("accessible method -> public",
                (run.access & Opcodes.ACC_PUBLIC) != 0 && (run.access & Opcodes.ACC_PRIVATE) == 0);

        var hook = method(node, "hook");
        check("extendable private method -> protected, not final",
                (hook.access & Opcodes.ACC_PROTECTED) != 0
                        && (hook.access & Opcodes.ACC_FINAL) == 0
                        && (hook.access & Opcodes.ACC_PRIVATE) == 0);

        // 幂等：第二次不应再产生改动
        check("second pass is a no-op", !engine.transform(node, Type.getObjectType("test/Target"), null));

        // 描述符不匹配：不能误伤同名不同签名的方法
        var other = new ClassNode();
        other.access = Opcodes.ACC_PUBLIC;
        other.name = "test/Target";
        other.superName = "java/lang/Object";
        other.methods.add(method(Opcodes.ACC_PRIVATE, "run", "(I)V"));
        var engine2 = engine("accessWidener v2 official\naccessible method test/Target run ()V\n", Map.of());
        engine2.transform(other, Type.getObjectType("test/Target"), null);
        check("descriptor mismatch untouched",
                (method(other, "run").access & Opcodes.ACC_PRIVATE) != 0);
    }

    // ------------------------------------------------------------ transitive

    private static void transitive() throws Exception {
        var base = classBytes("test/Base", "java/lang/Object", new String[0], Opcodes.ACC_PROTECTED, "tick");
        var sub = classBytes("test/Sub", "test/Base", new String[0], Opcodes.ACC_PROTECTED, "tick");
        var deep = classBytes("test/Deep", "test/Sub", new String[0], Opcodes.ACC_PROTECTED, "tick");
        var unrelated = classBytes("test/Other", "java/lang/Object", new String[0], Opcodes.ACC_PROTECTED, "tick");

        var engine = engine(
                "accessWidener v2 official\ntransitive-accessible method test/Base tick ()V\n",
                Map.of("test/Base", base, "test/Sub", sub, "test/Deep", deep, "test/Other", unrelated));

        check("transitive reaches direct subclass", engine.handles(Type.getObjectType("test/Sub")));
        check("transitive reaches grandchild", engine.handles(Type.getObjectType("test/Deep")));
        check("transitive skips unrelated class", !engine.handles(Type.getObjectType("test/Other")));

        var subNode = nodeFrom(sub);
        check("transitive rewrites subclass override", engine.transform(subNode, Type.getObjectType("test/Sub"), null));
        check("subclass tick is public", (method(subNode, "tick").access & Opcodes.ACC_PUBLIC) != 0);

        var otherNode = nodeFrom(unrelated);
        check("unrelated untouched", !engine.transform(otherNode, Type.getObjectType("test/Other"), null));

        // 没有 transitive 条目时，未命中的类必须走快速路径
        var plain = engine("accessWidener v2 official\naccessible class test/Base\n", Map.of("test/Base", base));
        check("no transitive -> fast reject", !plain.handles(Type.getObjectType("test/Sub")));
    }

    // ------------------------------------------------------------ 命名空间

    private static void namespaceGate() throws Exception {
        var file = AccessWidenerParser.parse(
                "old.aw", new StringReader("accessWidener v2 intermediary\naccessible class test/Target\n"));
        var engine = FabricAccessWidenerEngine.create(ClassHierarchySource.EMPTY, List.of(file));

        check("intermediary rejected", engine.rejectedFiles().size() == 1);
        check("rejected file contributes no entries", engine.isEmpty());
        check("rejected file does not handle class", !engine.handles(Type.getObjectType("test/Target")));
    }

    // ------------------------------------------------------------ helpers

    private static FabricAccessWidenerEngine engine(String awText, Map<String, byte[]> bytecode) throws Exception {
        var file = AccessWidenerParser.parse("test.aw", new StringReader(awText));
        ClassHierarchySource source = name -> {
            var bytes = bytecode.get(name);
            if (bytes == null) {
                throw new ClassNotFoundException(name);
            }
            return bytes;
        };
        return FabricAccessWidenerEngine.create(source, List.of(file));
    }

    private static byte[] classBytes(String name, String superName, String[] interfaces, int methodAccess, String methodName) {
        var cw = new ClassWriter(0);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, interfaces);
        var mv = cw.visitMethod(methodAccess, methodName, "()V", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static ClassNode nodeFrom(byte[] bytes) {
        var node = new ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static MethodNode method(ClassNode node, String name) {
        return node.methods.stream()
                .filter(m -> m.name.equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing method " + name));
    }

    private static FieldNode field(ClassNode node, String name) {
        return node.fields.stream()
                .filter(f -> f.name.equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing field " + name));
    }

    private static MethodNode method(int access, String name, String desc) {
        var node = new MethodNode(access, name, desc, null, null);
        node.maxStack = 0;
        node.maxLocals = 1;
        return node;
    }

    private static void expectFailure(String what, String awText) {
        try {
            AccessWidenerParser.parse("bad.aw", new StringReader(awText));
            check(what, false);
        } catch (Exception e) {
            check(what, e instanceof AccessWidenerFormatException);
        }
    }

    private static void check(String what, boolean condition) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL  " + what);
        }
    }
}
