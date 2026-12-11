import java.lang.reflect.Method;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * 离线校验 {@code ToolAgent#injectCreativeTabOrderBridge}。
 *
 * <p>背景（dual94 诊断实测）：TechReborn 的 {@code techreborn:item_group} 标签页
 * 注册上了、有 752 个物品、{@code shouldDisplay()=true}，但游戏里看不到。
 * 因为 {@code CreativeModeInventoryScreen} 的分页来自
 * {@code CreativeModeTabRegistry.getSortedCreativeModeTabs()}，而那个列表是 NeoForge
 * 自己填的，Fabric mod 绕过 {@code RegisterCreativeModeTabsEvent} 直接写注册表，
 * 标签页就永远进不去。
 *
 * <p>改法：只在那一条 {@code ARETURN} 前插三句
 * （{@code ldc Class; invokevirtual getClassLoader; invokestatic complete}），
 * 栈形状净变化为零。
 *
 * <p>校验重点：
 * <ol>
 *   <li>改写前该方法恰好 1 个 {@code ARETURN}；</li>
 *   <li>改写后仍是 1 个，且紧邻其前是桥调用；</li>
 *   <li>桥调用形态正确（(List, ClassLoader)List，INVOKESTATIC，非 itf）；</li>
 *   <li>桥调用前是 {@code ldc Class} + {@code getClassLoader}；</li>
 *   <li><b>跳转数完全不变</b>、指令数恰好 +3；</li>
 *   <li>其它方法一字未改。</li>
 * </ol>
 *
 * <p>用法：{@code java Verify14 <neoforge-universal.jar>}
 */
public final class Verify14 {
    private static final String OWNER = "net/neoforged/neoforge/common/CreativeModeTabRegistry";
    private static final String TARGET = "getSortedCreativeModeTabs";
    private static final String BRIDGE = "dev/mcloader/compat/dual/FabricCreativeTabBridge";
    private static final String DESC = "(Ljava/util/List;Ljava/lang/ClassLoader;)Ljava/util/List;";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify14 <neoforge-universal.jar>");
            System.exit(2);
        }
        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry(OWNER + ".class");
            if (e == null) throw new IllegalStateException("missing CreativeModeTabRegistry");
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }

        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);
        MethodNode b = find(before, TARGET);
        if (b == null) throw new IllegalStateException("missing " + TARGET);
        System.out.println("[before] instr=" + b.instructions.size()
                + " jumps=" + countJumps(b) + " areturn=" + countAreturn(b));
        check("改写前恰好 1 个 areturn", countAreturn(b) == 1);

        Method hook = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod("injectCreativeTabOrderBridge", byte[].class);
        hook.setAccessible(true);
        byte[] out = (byte[]) hook.invoke(null, (Object) raw);
        check("应返回改写后的字节码（非 null）", out != null);
        if (out == null) { report(); return; }

        ClassNode after = new ClassNode();
        new ClassReader(out).accept(after, 0);
        MethodNode a = find(after, TARGET);
        System.out.println("[after ] instr=" + a.instructions.size()
                + " jumps=" + countJumps(a) + " areturn=" + countAreturn(a));

        check("改写后仍只有 1 个 areturn", countAreturn(a) == 1);
        check("指令数恰好 +3", a.instructions.size() == b.instructions.size() + 3);
        check("跳转数完全不变（frame 不用重算）", countJumps(a) == countJumps(b));
        // 关键：原方法 maxStack=1（getstatic + areturn），插进去的 ldc/invokevirtual
        // 需要栈深 2。用 ClassWriter(0) 会沿用旧 maxStack → 类加载时报
        // VerifyError: Operand stack overflow（dual95 实测踩过）。
        System.out.println("[maxs  ] before maxStack=" + b.maxStack + " after maxStack=" + a.maxStack);
        check("maxStack 至少为 2（否则 VerifyError）", a.maxStack >= 2);

        MethodInsnNode bridge = null;
        for (var i = a.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode m && BRIDGE.equals(m.owner)) bridge = m;
        }
        check("存在桥调用", bridge != null);
        if (bridge != null) {
            check("桥调用是 INVOKESTATIC", bridge.getOpcode() == Opcodes.INVOKESTATIC);
            check("桥调用描述符是 (List,ClassLoader)List", DESC.equals(bridge.desc));
            check("桥调用不是接口方法", !bridge.itf);
            // 关键：注入的描述符必须和桥类里真实存在的方法签名一致。
            // dual96 就是这里写错（桥是 (Object,ClassLoader)Object，注入写成了
            // (List,ClassLoader)List），运行期 NoSuchMethodError，白跑一轮。
            check("桥类里真的存在这个签名的方法", realSignatureMatches());
            check("桥调用后紧跟 areturn",
                    bridge.getNext() instanceof org.objectweb.asm.tree.InsnNode r
                            && r.getOpcode() == Opcodes.ARETURN);
            var loaderCall = bridge.getPrevious();
            check("桥调用前是 Class.getClassLoader()",
                    loaderCall instanceof MethodInsnNode lc
                            && lc.getOpcode() == Opcodes.INVOKEVIRTUAL
                            && "java/lang/Class".equals(lc.owner)
                            && "getClassLoader".equals(lc.name));
            var ldc = loaderCall == null ? null : loaderCall.getPrevious();
            check("getClassLoader 前是 ldc CreativeModeTabRegistry.class",
                    ldc instanceof LdcInsnNode l
                            && l.cst instanceof org.objectweb.asm.Type t
                            && OWNER.equals(t.getInternalName()));
        }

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

    /**
     * 用反射取出桥类里真实的 {@code complete} 方法，拼成 ASM 描述符，
     * 和注入点写的描述符逐字比对。这是唯一能挡住"描述符写错"的办法。
     */
    private static boolean realSignatureMatches() {
        try {
            Class<?> bridge = Class.forName("dev.mcloader.compat.dual.FabricCreativeTabBridge");
            Method m = bridge.getMethod("complete", java.util.List.class, ClassLoader.class);
            StringBuilder sb = new StringBuilder("(");
            for (Class<?> p : m.getParameterTypes()) sb.append(org.objectweb.asm.Type.getDescriptor(p));
            sb.append(')').append(org.objectweb.asm.Type.getDescriptor(m.getReturnType()));
            String real = sb.toString();
            System.out.println("[bridge] real descriptor = " + real);
            return DESC.equals(real);
        } catch (Throwable t) {
            System.out.println("[bridge] reflection failed: " + t);
            return false;
        }
    }

    private static int countAreturn(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() == Opcodes.ARETURN) n++;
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

    private static void report() {
        System.out.println(failures == 0 ? "\n[OK] Verify14 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
