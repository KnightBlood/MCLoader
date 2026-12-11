package dev.mcloader.compat.dual;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * 在 <b>app 类加载器</b>上重建 Fabric 的 dimension 扩展接口，并让 DFU 的
 * {@code TaggedChoice} / {@code TaggedChoice$TaggedChoiceType} 实现它们。
 *
 * <h2>为什么必须这样做（而不是交给 Mixin）</h2>
 * {@code datafixerupper-10.0.21.jar} 位于 JVM 启动 classpath（app loader，unnamed module），
 * 而 Mixin 只处理 TRANSFORMER 模块里的类。Fabric 的两个 mixin
 * （{@code TaggedChoiceMixin} / {@code TaggedChoiceTaggedChoiceTypeMixin}）
 * 把 {@code TaggedChoiceExtension} / {@code TaggedChoiceTypeExtension} 织进这两个类，
 * 在纯 Fabric 环境下 DFU 由 Knot 加载、mixin 能生效；在这里 DFU 由 app loader 加载，
 * Mixin 永远追不上，运行期 {@code (TaggedChoiceExtension) taggedChoice} 必然
 * {@code ClassCastException}。
 *
 * <h2>类型同一性问题与本类的解法</h2>
 * Fabric handler（TRANSFORMER 模块里）的 cast 会解析 TRANSFORMER 定义的接口类；
 * DFU 实例 implements 的必须也是同一个 Class 才不会 CCE。
 * app loader 是 TRANSFORMER 的 <b>parent</b>，且 JVM 类委托是 parent-first：
 * <ol>
 *   <li>agent 在 premain 里用 {@code defineClass} 把 Fabric jar 里的两个接口类
 *       原样定义到 app loader（unnamed module）——它们必须先于 TRANSFORMER 定义，
 *       否则 TRANSFORMER 自己 define 后 parent 命不中；</li>
 *   <li>TRANSFORMER 加载同名类时委托 parent 直接命中同一个 Class；</li>
 *   <li>DFU 类由 agent 织入 {@code implements}，两个 loader 看到的是同一个接口；</li>
 *   <li>cast 成功，{@code invokeinterface} 走 DFU 侧的实现。</li>
 * </ol>
 *
 * <p>接口类的字节码从 <b>同一个 mods 目录里的 fabric-dimensions-v1 jar</b> 读出，
 * 不在本工具里硬编码，保证与 Fabric 版本一致。
 */
public final class DfuTaggedChoiceBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final String TAGGED_CHOICE =
            "com/mojang/datafixers/types/templates/TaggedChoice";
    private static final String TAGGED_CHOICE_TYPE =
            "com/mojang/datafixers/types/templates/TaggedChoice$TaggedChoiceType";

    /** DFU 类名 -> 要织入的接口内部名。 */
    private static final Map<String, String> TARGETS = Map.of(
            TAGGED_CHOICE,
            "dev/mcloader/compat/dual/bridge/TaggedChoiceExtension",
            TAGGED_CHOICE_TYPE,
            "dev/mcloader/compat/dual/bridge/TaggedChoiceTypeExtension");

    /** 接口内部名 -> 定义标志（防止重复 define）。 */
    private static final Map<String, Boolean> DEFINED = new ConcurrentHashMap<>();

    private static final String FIELD = "fabric$failSoft";
    private static final String SETTER = "fabric$setFailSoft";
    private static final String GETTER = "fabric$isFailSoft";

    private DfuTaggedChoiceBridge() {}

    /**
     * 确认桥接口确实在 app loader 上。
     *
     * <p>桥接口 {@code dev.mcloader.compat.dual.bridge.*} 随工具 jar 一起在
     * app classpath 上，{@code Class.forName} 直接就能拿到 —— 不需要再从 mods 目录
     * 读 Fabric 的接口字节码、也不需要 {@code appendToSystemClassLoaderSearch}。
     *
     * <p>之前那套做法失败的原因已记在 {@link #TARGETS} 的注释里：Fabric 的
     * {@code net.fabricmc.fabric.impl.dimension} 包被 fabric 模块占用，
     * {@code ModuleClassLoader.loadClass} 的 packageLookup 会让 TRANSFORMER 永远
     * 自己定义那个接口类，parent 委托不生效。换成工具自己的包名就绕开了这个约束。
     */
    public static List<String> predefineInterfaces(Object ignoredInstrumentation, Path ignoredModsDir) {
        var out = new ArrayList<String>();
        var appLoader = DfuTaggedChoiceBridge.class.getClassLoader();
        for (String internalName : TARGETS.values()) {
            String dotted = internalName.replace('/', '.');
            try {
                Class.forName(dotted, false, appLoader);
                out.add(dotted + ": present on app loader (provided by tool jar)");
            } catch (ClassNotFoundException e) {
                out.add(dotted + ": MISSING from tool jar — DFU bridge will fall back to no-op");
            }
        }
        return out;
    }

    /**
     * agent 的 transform 回调入口。命中 DFU 类时返回织入后的字节码，否则返回 null。
     */
    public static byte[] transform(String className, byte[] classfileBuffer) {
        String target = TARGETS.get(className);
        if (target == null) {
            return null;
        }
        try {
            var reader = new ClassReader(classfileBuffer);
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean isType = TAGGED_CHOICE_TYPE.equals(className);
            reader.accept(new WeavingVisitor(writer, target, isType), 0);
            LOGGER.info("[MCLoader/Compat] dfu bridge: wove " + target + " into " + className);
            return writer.toByteArray();
        } catch (RuntimeException e) {
            LOGGER.info("[MCLoader/Compat] dfu bridge failed for " + className + ": " + e);
            return null;
        }
    }

    /**
     * Fabric 侧 handler 的运行时兜底入口：不依赖接口同一性，按方法名反射调用。
     * 接口织入路径正常工作时用不到它；留作诊断对照。
     *
     * @return 是否成功（实例没有扩展方法时返回 false，调用方回退为原行为）
     */
    public static boolean setFailSoft(Object instance, boolean failSoft) {
        if (instance == null) {
            return false;
        }
        try {
            var method = instance.getClass().getMethod(SETTER, boolean.class);
            method.invoke(instance, failSoft);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    /** 给 DFU 类织入接口实现。 */
    private static final class WeavingVisitor extends ClassVisitor {
        private final String interfaceDesc;
        private final boolean isType;
        private boolean hasField;

        WeavingVisitor(ClassWriter writer, String interfaceDesc, boolean isType) {
            super(Opcodes.ASM9, writer);
            this.interfaceDesc = interfaceDesc;
            this.isType = isType;
        }

        @Override
        public void visit(int version, int access, String name, String signature,
                String superName, String[] interfaces) {
            var extended = new String[interfaces.length + 1];
            System.arraycopy(interfaces, 0, extended, 0, interfaces.length);
            extended[interfaces.length] = interfaceDesc;
            super.visit(version, access, name, signature, superName, extended);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor,
                String signature, Object value) {
            if (FIELD.equals(name)) {
                hasField = true;
            }
            return super.visitField(access, name, descriptor, signature, value);
        }

        @Override
        public void visitEnd() {
            if (!hasField) {
                cv.visitField(Opcodes.ACC_PRIVATE, FIELD, "Z", null, null).visitEnd();
            }
            // setter
            var mv = cv.visitMethod(Opcodes.ACC_PUBLIC, SETTER, "(Z)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            mv.visitFieldInsn(Opcodes.PUTFIELD, currentClass(), FIELD, "Z");
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
            // getter
            mv = cv.visitMethod(Opcodes.ACC_PUBLIC, GETTER, "()Z", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, currentClass(), FIELD, "Z");
            mv.visitInsn(Opcodes.IRETURN);
            mv.visitMaxs(1, 1);
            mv.visitEnd();
            cv.visitEnd();
        }

        private String currentClass() {
            // ClassVisitor 不直接暴露类名；DFU 类名是已知的两个目标之一
            return isType ? TAGGED_CHOICE_TYPE : TAGGED_CHOICE;
        }
    }
}
