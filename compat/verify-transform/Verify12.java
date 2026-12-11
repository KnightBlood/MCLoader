import java.lang.reflect.Method;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 离线校验 {@code ToolAgent#fixLivingEntitySelfShadow}。
 *
 * <p>背景：dual86/dual89 进世界后第一条实体 tick 必崩：
 * <pre>
 *   AbstractMethodError: Receiver class ...Cod does not define or inherit an
 *   implementation of the resolved method 'LivingEntity self()'
 *   of interface ILivingEntityExtension
 *     at ILivingEntityExtension.canDrownInFluidType(ILivingEntityExtension.java:55)
 * </pre>
 *
 * <p>根因（dual90 的 diag-classes 字节码转储确认）：Fabric 的
 * {@code fabric-entity-events-v1} → {@code effect.LivingEntityMixin} 里有
 * {@code private LivingEntity self()}，被 Mixin 合并进 {@code LivingEntity} 后
 * 遮蔽了 NeoForge {@code ILivingEntityExtension} 的 {@code public default self()}。
 * JVM 的 {@code find_private} 查找优先命中父类链上的 private 方法，
 * 而 private 方法不能实现 {@code invokeinterface} → AbstractMethodError。
 *
 * <p>两条路径都要校验：
 * <ol>
 *   <li><b>真实 jar</b>（没有 {@code self()}）→ 补一个 public 的具体实现；</li>
 *   <li><b>运行时转储</b>（有 private {@code self()}）→ 只把 access 提到 public，
 *       方法体 / 指令 / 其它方法一律不动。</li>
 * </ol>
 *
 * <p>用法：{@code java Verify12 <patched-mc.jar> [runtime-LivingEntity.class]}
 */
public final class Verify12 {
    private static final String SELF_DESC = "()Lnet/minecraft/world/entity/LivingEntity;";
    private static final String IFACE = "net/neoforged/neoforge/common/extensions/ILivingEntityExtension";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify12 <patched-mc.jar> [runtime-LivingEntity.class]");
            System.exit(2);
        }

        Method hook = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod("fixLivingEntitySelfShadow", byte[].class);
        hook.setAccessible(true);

        // ---------- 路径 1：真实 jar（无 self） ----------
        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry("net/minecraft/world/entity/LivingEntity.class");
            if (e == null) throw new IllegalStateException("missing LivingEntity");
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }
        System.out.println("=== 路径 1：patched jar（无 self） ===");
        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);
        System.out.println("[before] methods=" + before.methods.size() + " interfaces=" + before.interfaces);
        check("改写前不应声明 self()", findSelf(before) == null);
        check("改写前应 implements ILivingEntityExtension", before.interfaces.contains(IFACE));

        byte[] out = (byte[]) hook.invoke(null, (Object) raw);
        check("无 self 时应补出方法（非 null）", out != null);
        if (out != null) {
            ClassNode after = new ClassNode();
            new ClassReader(out).accept(after, 0);
            MethodNode self = findSelf(after);
            check("改写后应声明 self()", self != null);
            if (self != null) {
                check("方法数恰好 +1", after.methods.size() == before.methods.size() + 1);
                check("接口表不变", after.interfaces.equals(before.interfaces));
                check("access 是 public", (self.access & Opcodes.ACC_PUBLIC) != 0);
                check("不能是 private", (self.access & Opcodes.ACC_PRIVATE) == 0);
                check("不能是 abstract", (self.access & Opcodes.ACC_ABSTRACT) == 0);
                check("方法体应为 ALOAD_0; ARETURN", bodyIsSelfReturn(self));
                check("maxStack >= 1", self.maxStack >= 1);
                check("maxLocals >= 1", self.maxLocals >= 1);
            }
            check("幂等：对结果再跑应返回 null", ((byte[]) hook.invoke(null, (Object) out)) == null);
        }

        // ---------- 路径 2：运行时转储（private self） ----------
        if (args.length >= 2) {
            System.out.println("\n=== 路径 2：运行时转储（private self 遮蔽） ===");
            byte[] runtime = java.nio.file.Files.readAllBytes(java.nio.file.Path.of(args[1]));
            ClassNode rb = new ClassNode();
            new ClassReader(runtime).accept(rb, 0);
            MethodNode priv = findSelf(rb);
            check("转储里应有 self()", priv != null);
            if (priv == null) { report(); return; }
            System.out.println("[before] self.access=" + Integer.toHexString(priv.access)
                    + " methods=" + rb.methods.size());
            check("转储里的 self() 应是 private（复现根因）",
                    (priv.access & Opcodes.ACC_PRIVATE) != 0);
            String bodyBefore = bodyText(priv);

            byte[] fixed = (byte[]) hook.invoke(null, (Object) runtime);
            check("private self() 应被改写（非 null）", fixed != null);
            if (fixed != null) {
                ClassNode ra = new ClassNode();
                new ClassReader(fixed).accept(ra, 0);
                MethodNode fs = findSelf(ra);
                check("改写后 self() 仍存在", fs != null);
                if (fs != null) {
                    System.out.println("[after ] self.access=" + Integer.toHexString(fs.access)
                            + " methods=" + ra.methods.size());
                    check("access 变成 public", (fs.access & Opcodes.ACC_PUBLIC) != 0);
                    check("不再带 private 位", (fs.access & Opcodes.ACC_PRIVATE) == 0);
                    check("不再是 protected", (fs.access & Opcodes.ACC_PROTECTED) == 0);
                    check("其它 access 位保持不变（非 abstract/static）",
                            (fs.access & Opcodes.ACC_ABSTRACT) == 0
                                    && (fs.access & Opcodes.ACC_STATIC) == 0);
                    check("方法体一字未改", bodyBefore.equals(bodyText(fs)));
                    check("方法总数不变（只改 flag，不增删）", ra.methods.size() == rb.methods.size());
                    check("接口表不变", ra.interfaces.equals(rb.interfaces));
                    check("父类不变", java.util.Objects.equals(ra.superName, rb.superName));
                }
                check("幂等：对结果再跑应返回 null", ((byte[]) hook.invoke(null, (Object) fixed)) == null);
            }
        } else {
            System.out.println("\n（跳过路径 2：未提供运行时转储文件）");
        }

        report();
    }

    private static boolean bodyIsSelfReturn(MethodNode mn) {
        var ops = new java.util.ArrayList<Integer>();
        for (var i = mn.instructions.iterator(); i.hasNext(); ) {
            var insn = i.next();
            if (insn.getOpcode() >= 0) ops.add(insn.getOpcode());
        }
        return ops.size() == 2 && ops.get(0) == Opcodes.ALOAD && ops.get(1) == Opcodes.ARETURN;
    }

    private static String bodyText(MethodNode mn) {
        StringBuilder sb = new StringBuilder();
        for (var i = mn.instructions.iterator(); i.hasNext(); ) {
            var insn = i.next();
            sb.append(insn.getOpcode() == -1 ? insn.getClass().getSimpleName() : insn.getOpcode())
              .append(' ');
        }
        return sb.toString().trim();
    }

    private static MethodNode findSelf(ClassNode cn) {
        for (MethodNode mn : cn.methods) {
            if ("self".equals(mn.name) && SELF_DESC.equals(mn.desc)) return mn;
        }
        return null;
    }

    private static void report() {
        System.out.println(failures == 0 ? "\n[OK] Verify12 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
