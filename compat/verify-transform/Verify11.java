import java.lang.reflect.Method;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 离线校验 {@code ToolAgent#injectFluidOverlayBridge}。
 *
 * <p>背景：Fabric 的 {@code FluidRendererMixin#modifyNonOverlayCheck} 用 MixinExtras
 * 表达式抓 vanilla 的 {@code block instanceof HalfTransparentBlock}；NeoForge 26.3
 * 把这段判定换成了 {@code BlockState.shouldDisplayFluidOverlay(...)Z}，表达式匹配不到，
 * {@code FluidRenderer} 加载直接 FATAL。
 *
 * <p>改写是把那次 {@code INVOKEVIRTUAL} 原地换成 {@code INVOKESTATIC} 桥调用：
 * <b>只改一条指令的 owner/name/desc/opcode，不增删指令、不改跳转</b>，
 * 因此栈形状与 stackmap frame 全都不用动。校验就盯这几点。
 *
 * <p>用法：{@code java Verify11 <patched-mc.jar>}
 */
public final class Verify11 {
    private static final String BRIDGE = "dev/mcloader/compat/dual/FabricFluidOverlayBridge";
    private static final String DESC = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Z";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify11 <patched-mc.jar>");
            System.exit(2);
        }

        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry("net/minecraft/client/renderer/block/FluidRenderer.class");
            if (e == null) throw new IllegalStateException("missing FluidRenderer");
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }

        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);
        MethodNode m0 = find(before, "tesselate");
        if (m0 == null) throw new IllegalStateException("missing tesselate");

        int instrBefore = m0.instructions.size();
        int jumpsBefore = countJumps(m0);
        int virtBefore = countVirt(m0);
        System.out.println("[before] instructions=" + instrBefore + " jumps=" + jumpsBefore
                + " shouldDisplayFluidOverlay(INVOKEVIRTUAL)=" + virtBefore);
        check("改写前应恰好 1 次 INVOKEVIRTUAL shouldDisplayFluidOverlay", virtBefore == 1);

        ClassNode after = new ClassNode();
        Method hook = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod("injectFluidOverlayBridge", byte[].class);
        hook.setAccessible(true);
        byte[] out = (byte[]) hook.invoke(null, (Object) raw);
        check("应返回改写后的字节码（非 null）", out != null);
        if (out == null) {
            report();
            return;
        }
        new ClassReader(out).accept(after, 0);
        MethodNode m1 = find(after, "tesselate");

        int instrAfter = m1.instructions.size();
        int jumpsAfter = countJumps(m1);
        System.out.println("[after ] instructions=" + instrAfter + " jumps=" + jumpsAfter
                + " shouldDisplayFluidOverlay(INVOKEVIRTUAL)=" + countVirt(m1));
        check("指令条数不变（只替换、不增删）", instrAfter == instrBefore);
        check("跳转数不变（frame 不用重算）", jumpsAfter == jumpsBefore);
        check("不再有 INVOKEVIRTUAL shouldDisplayFluidOverlay", countVirt(m1) == 0);

        boolean bridged = false;
        for (var insn = m1.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (!BRIDGE.equals(call.owner) || !"shouldDisplayFluidOverlay".equals(call.name)) continue;
            bridged = true;
            check("桥调用应是 INVOKESTATIC", call.getOpcode() == Opcodes.INVOKESTATIC);
            check("桥调用描述符应是 4 参 Object -> Z", DESC.equals(call.desc));
            check("桥调用不应标记为接口方法", !call.itf);
        }
        check("存在桥调用", bridged);

        // 全类范围内不应再有别的调用点被误改
        int total = 0;
        for (var mn : after.methods) {
            for (var insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && BRIDGE.equals(call.owner)) total++;
            }
        }
        check("整个 FluidRenderer 里桥调用恰好 1 处", total == 1);

        report();
    }

    private static void report() {
        System.out.println(failures == 0 ? "\n[OK] Verify11 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    private static MethodNode find(ClassNode cn, String name) {
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(name)) return mn;
        }
        return null;
    }

    private static int countVirt(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && "shouldDisplayFluidOverlay".equals(call.name)) n++;
        }
        return n;
    }

    private static int countJumps(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            int op = i.getOpcode();
            if ((op >= Opcodes.IFEQ && op <= Opcodes.GOTO) || op == Opcodes.JSR
                    || i instanceof org.objectweb.asm.tree.TableSwitchInsnNode
                    || i instanceof org.objectweb.asm.tree.LookupSwitchInsnNode) n++;
        }
        return n;
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
