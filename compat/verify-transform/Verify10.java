import java.lang.reflect.Method;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 离线校验 {@code MixinClassNodeBridge#neutralizeUnknownAddonThrow}。
 *
 * <p>背景：Fabric 的 {@code ServerCommonPacketListenerImplMixin.handleCustomPayloadReceivedAsync}
 * 在 {@code getAddon()} 不是 {@code ServerConfigurationNetworkAddon} 时
 * {@code throw new IllegalStateException("Unknown addon")}。NeoForge 把 play 阶段也走
 * {@code ServerCommonPacketListenerImpl.handleCustomPayload}，此时 addon 是
 * {@code ServerPlayNetworkAddon} → 断言必然触发 → netty 断开连接。
 * FFAPI 直接把这行注释掉。
 *
 * <p>改写策略是 {@code ATHROW -> POP; RETURN}，**不删指令、不加跳转**，
 * 所以校验重点是"栈形状相关的三条不变量"：
 * <ol>
 *   <li>方法里不再有 {@code ATHROW}；</li>
 *   <li>原位置变成 {@code POP} 紧跟 {@code RETURN}；</li>
 *   <li>跳转指令总数不变（证明没有引入新分支目标，stackmap frame 无需重算）；</li>
 *   <li>{@code new IllegalStateException} 仍在（保留原有栈高度，POP 才有东西可弹）。</li>
 * </ol>
 *
 * <p>用法：{@code java Verify10 <fabric-networking-api-v1.jar>}
 */
public final class Verify10 {
    private static final String MIXIN = "net/fabricmc/fabric/mixin/networking/ServerCommonPacketListenerImplMixin";
    private static final String HANDLER = "handleCustomPayloadReceivedAsync";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify10 <fabric-networking-api-v1.jar>");
            System.exit(2);
        }

        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry(MIXIN + ".class");
            if (e == null) throw new IllegalStateException("missing " + MIXIN);
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }

        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);
        MethodNode m0 = find(before, HANDLER);
        if (m0 == null) throw new IllegalStateException("missing handler " + HANDLER);

        int athrowBefore = countOpcode(m0, Opcodes.ATHROW);
        int jumpsBefore = countJumps(m0);
        System.out.println("[before] ATHROW=" + athrowBefore + " jumps=" + jumpsBefore
                + " instructions=" + m0.instructions.size());
        check("改写前应恰好有 1 个 ATHROW", athrowBefore == 1);

        // 走真实实现（private static，反射调用）
        ClassNode after = new ClassNode();
        new ClassReader(raw).accept(after, 0);
        Method hook = Class.forName("dev.mcloader.compat.mixin.MixinClassNodeBridge")
                .getDeclaredMethod("neutralizeUnknownAddonThrow", ClassNode.class);
        hook.setAccessible(true);
        hook.invoke(null, after);

        MethodNode m1 = find(after, HANDLER);
        int athrowAfter = countOpcode(m1, Opcodes.ATHROW);
        int jumpsAfter = countJumps(m1);
        System.out.println("[after ] ATHROW=" + athrowAfter + " jumps=" + jumpsAfter
                + " instructions=" + m1.instructions.size());

        check("改写后不应再有 ATHROW", athrowAfter == 0);
        check("跳转指令数不变（无新增分支目标 -> frame 不用重算）", jumpsAfter == jumpsBefore);

        // POP 紧跟 RETURN
        boolean found = false;
        for (var insn = m1.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() != Opcodes.POP) continue;
            var next = insn.getNext();
            if (next instanceof InsnNode ni && ni.getOpcode() == Opcodes.RETURN) {
                found = true;
                // 前一条必须是 invokespecial <init>（IllegalStateException 构造完）
                var prev = insn.getPrevious();
                check("POP 前一条应是 invokespecial（栈上恰有一个异常对象可弹）",
                        prev instanceof org.objectweb.asm.tree.MethodInsnNode ctor
                                && "<init>".equals(ctor.name)
                                && "java/lang/IllegalStateException".equals(ctor.owner));
                break;
            }
        }
        check("存在 POP 紧跟 RETURN 的替换点", found);

        // else 分支的 new 仍在（否则栈高度不够 pop）
        boolean hasNew = false;
        for (var insn = m1.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof org.objectweb.asm.tree.TypeInsnNode t
                    && t.getOpcode() == Opcodes.NEW
                    && "java/lang/IllegalStateException".equals(t.desc)) {
                hasNew = true;
                break;
            }
        }
        check("new IllegalStateException 仍保留（保证 POP 有对象可弹）", hasNew);

        System.out.println(failures == 0 ? "\n[OK] Verify10 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    private static MethodNode find(ClassNode cn, String name) {
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(name)) return mn;
        }
        return null;
    }

    private static int countOpcode(MethodNode mn, int opcode) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() == opcode) n++;
        }
        return n;
    }

    private static int countJumps(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            int op = i.getOpcode();
            if ((op >= Opcodes.IFEQ && op <= Opcodes.GOTO)
                    || op == Opcodes.JSR
                    || i instanceof org.objectweb.asm.tree.TableSwitchInsnNode
                    || i instanceof org.objectweb.asm.tree.LookupSwitchInsnNode) {
                n++;
            }
        }
        return n;
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
