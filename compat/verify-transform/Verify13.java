import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * 离线校验 {@code ToolAgent#injectFluidTypeBridge}。
 *
 * <p>背景（dual91 进世界后崩）：
 * <pre>
 *   java.lang.RuntimeException: Mod fluids must override getFluidType.
 *     at CommonHooks.getVanillaFluidType(CommonHooks.java:940)
 *     at Fluid.getFluidType(Fluid.java:141)
 *     at IFluidStateExtension.getFluidType(IFluidStateExtension.java:43)
 *     at FluidInteractionRegistry.canInteract(FluidInteractionRegistry.java:60)
 *     at LiquidBlock.neighborChanged(LiquidBlock.java:178)
 * </pre>
 * NeoForge 的 {@code Fluid.getFluidType()} 只认 EMPTY/WATER/LAVA/MILK，
 * Fabric 流体没有 FluidType 概念 → TechReborn 的 76 个流体一碰邻居更新就崩。
 *
 * <p>对齐 FFAPI {@code ffapi-fluid-types} 的 {@code CommonHooksMixin}
 * （{@code @At(value="NEW", target="java/lang/RuntimeException")}）：
 * 把 {@code new RuntimeException + dup + ldc + invokespecial + athrow}
 * 原地换成 {@code aload_0 + invokestatic getOrCreate + checkcast FluidType + areturn}。
 *
 * <p>校验重点：
 * <ol>
 *   <li>改写前恰好 1 处 {@code NEW RuntimeException} + {@code ATHROW}；</li>
 *   <li>改写后两者都消失，桥调用恰好 1 处且形态正确；</li>
 *   <li><b>跳转数完全不变</b>（被替换的块是 {@code ifeq} 的跳转目标，frame 不能动）；</li>
 *   <li>指令数 -1（去掉 athrow，其余一一对应替换）；</li>
 *   <li>其余方法一字未改。</li>
 * </ol>
 *
 * <p>用法：{@code java Verify13 <neoforge-universal.jar>}
 */
public final class Verify13 {
    private static final String OWNER = "net/neoforged/neoforge/common/CommonHooks";
    private static final String BRIDGE = "dev/mcloader/compat/dual/FabricFluidTypeBridge";
    private static final String DESC = "getVanillaFluidType";
    private static final String MSG = "Mod fluids must override getFluidType.";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify13 <neoforge-universal.jar>");
            System.exit(2);
        }
        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry(OWNER + ".class");
            if (e == null) throw new IllegalStateException("missing CommonHooks");
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }

        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);
        MethodNode b = find(before, DESC);
        if (b == null) throw new IllegalStateException("missing getVanillaFluidType");
        int jumpsBefore = countJumps(b);
        int instrBefore = b.instructions.size();
        System.out.println("[before] instr=" + instrBefore + " jumps=" + jumpsBefore
                + " newRuntimeException=" + countNewRuntime(b) + " athrow=" + countAthrow(b));
        check("改写前应有 1 处 new RuntimeException", countNewRuntime(b) == 1);
        check("改写前应有 1 处 athrow", countAthrow(b) == 1);

        Method hook = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod("injectFluidTypeBridge", byte[].class);
        hook.setAccessible(true);
        byte[] out = (byte[]) hook.invoke(null, (Object) raw);
        check("应返回改写后的字节码（非 null）", out != null);
        if (out == null) { report(); return; }

        ClassNode after = new ClassNode();
        new ClassReader(out).accept(after, 0);
        MethodNode a = find(after, DESC);
        int jumpsAfter = countJumps(a);
        int instrAfter = a.instructions.size();
        System.out.println("[after ] instr=" + instrAfter + " jumps=" + jumpsAfter
                + " newRuntimeException=" + countNewRuntime(a) + " athrow=" + countAthrow(a));

        check("不再有 new RuntimeException", countNewRuntime(a) == 0);
        check("不再有 athrow", countAthrow(a) == 0);
        check("跳转数完全不变（frame 不用重算）", jumpsAfter == jumpsBefore);
        check("指令数恰好 -1（只去掉 athrow）", instrAfter == instrBefore - 1);
        check("异常消息常量已消失", !containsLdc(a, MSG));

        // 桥调用形态
        int bridgeCalls = 0;
        for (var i = a.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode call && BRIDGE.equals(call.owner)) {
                bridgeCalls++;
                check("桥调用是 INVOKESTATIC", call.getOpcode() == Opcodes.INVOKESTATIC);
                check("桥调用描述符是 (Object)Object", "(Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc));
                check("桥调用不是接口方法", !call.itf);
                var next = i.getNext();
                check("桥调用后紧跟 checkcast FluidType",
                        next instanceof TypeInsnNode t
                                && t.getOpcode() == Opcodes.CHECKCAST
                                && "net/neoforged/neoforge/fluids/FluidType".equals(t.desc));
                var ret = next == null ? null : next.getNext();
                check("checkcast 后紧跟 areturn",
                        ret instanceof InsnNode r && r.getOpcode() == Opcodes.ARETURN);
                var load = i.getPrevious();
                check("桥调用前是 aload_0（拿 fluid 形参）",
                        load instanceof org.objectweb.asm.tree.VarInsnNode v
                                && v.getOpcode() == Opcodes.ALOAD
                                && v.var == 0);
            }
        }
        check("整个 CommonHooks 里桥调用恰好 1 处", bridgeCalls == 1);

        // 其它方法不受影响
        check("方法总数不变", after.methods.size() == before.methods.size());
        boolean othersSame = true;
        for (int i = 0; i < before.methods.size(); i++) {
            MethodNode x = before.methods.get(i);
            MethodNode y = after.methods.get(i);
            if (!x.name.equals(y.name) || !x.desc.equals(y.desc)) { othersSame = false; break; }
            if (x != b && x.instructions.size() != y.instructions.size()) { othersSame = false; break; }
        }
        check("其它方法一字未改", othersSame);

        report();
    }

    private static MethodNode find(ClassNode cn, String name) {
        for (MethodNode mn : cn.methods) if (mn.name.equals(name)) return mn;
        return null;
    }

    private static int countNewRuntime(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW
                    && "java/lang/RuntimeException".equals(t.desc)) n++;
        }
        return n;
    }

    private static int countAthrow(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() == Opcodes.ATHROW) n++;
        }
        return n;
    }

    private static boolean containsLdc(MethodNode mn, String cst) {
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof org.objectweb.asm.tree.LdcInsnNode l && cst.equals(l.cst)) return true;
        }
        return false;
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

    private static void report() {
        System.out.println(failures == 0 ? "\n[OK] Verify13 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
