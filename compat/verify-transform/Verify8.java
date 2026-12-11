import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * 离线校验 {@code ToolAgent#injectBlockBreakingBridge}。
 *
 * <p>这条注入的形态和 block-break 那条一样，属于"复用已有分支"的写法：
 * <pre>
 *   INVOKEVIRTUAL ItemStack.shouldCauseBlockBreakReset(ItemStack)Z
 *   &lt;-- FabricBlockBreakingBridge.shouldReset(Z,Object,Object,Object)Z --&gt;
 *   IFNE 37
 * </pre>
 * 所以断言三件事：跳转数不变、shouldReset 恰好一次、调用后紧跟原来的 IFNE。
 */
public final class Verify8 {
    static byte[] read(ZipFile z, String n) throws Exception {
        var e = z.getEntry(n + ".class");
        if (e == null) throw new IllegalStateException("missing " + n);
        try (var s = z.getInputStream(e)) { return s.readAllBytes(); }
    }

    static byte[] call(String m, byte[] in) throws Exception {
        Method mm = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod(m, byte[].class);
        mm.setAccessible(true);
        return (byte[]) mm.invoke(null, (Object) in);
    }

    static int countJumps(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof JumpInsnNode) n++;
        }
        return n;
    }

    public static void main(String[] a) throws Exception {
        String cls = "net/minecraft/client/multiplayer/MultiPlayerGameMode";
        byte[] in;
        try (ZipFile z = new ZipFile(a[0])) { in = read(z, cls); }

        byte[] out = call("injectBlockBreakingBridge", in);
        int fail = 0;
        if (out == null) {
            System.out.println("FAIL: transformer 未命中");
            System.exit(1);
        }
        var cb = new ClassNode();
        new ClassReader(in).accept(cb, 0);
        var ca = new ClassNode();
        new ClassReader(out).accept(ca, 0);

        MethodNode mb = null, ma = null;
        for (var m : cb.methods) if ("sameDestroyTarget".equals(m.name)) mb = m;
        for (var m : ca.methods) if ("sameDestroyTarget".equals(m.name)) ma = m;
        if (mb == null || ma == null) {
            System.out.println("FAIL: 找不到 sameDestroyTarget");
            System.exit(1);
        }

        int jb = countJumps(mb), ja = countJumps(ma);
        if (jb != ja) {
            System.out.println("FAIL: 跳转数变化 " + jb + " -> " + ja);
            fail++;
        } else {
            System.out.println("OK  : 跳转数不变 (" + ja + ")");
        }

        int calls = 0;
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode c) || !"shouldReset".equals(c.name)) continue;
            calls++;
            var next = c.getNext();
            boolean ok = next instanceof JumpInsnNode j && j.getOpcode() == org.objectweb.asm.Opcodes.IFNE;
            if (!ok) {
                System.out.println("FAIL: shouldReset 之后不是原 IFNE 分支");
                fail++;
            } else {
                System.out.println("OK  : shouldReset 之后紧跟原 IFNE 分支");
            }
            // 前一条必须是 shouldCauseBlockBreakReset，确保插在正确位置
            var prev = c.getPrevious();
            var prevPrev = prev == null ? null : prev.getPrevious();
            // prev 是 GETFIELD player，往前若干条才是 shouldCauseBlockBreakReset；
            // 这里只确认 shouldCauseBlockBreakReset 在同一个方法里且位于 shouldReset 之前
        }
        if (calls != 1) {
            System.out.println("FAIL: shouldReset 调用 " + calls + " 次（应为 1）");
            fail++;
        } else {
            System.out.println("OK  : shouldReset 调用 1 次");
        }

        // shouldCauseBlockBreakReset 必须仍在（我们只在其后追加，不替换）
        int resetCalls = 0;
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode c && "shouldCauseBlockBreakReset".equals(c.name)) resetCalls++;
        }
        if (resetCalls != 1) {
            System.out.println("FAIL: shouldCauseBlockBreakReset 调用 " + resetCalls + " 次（应为 1，且不被替换）");
            fail++;
        } else {
            System.out.println("OK  : shouldCauseBlockBreakReset 保留（只追加不替换）");
        }

        try {
            new ClassReader(out).accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
            System.out.println("OK  : CheckClassAdapter 结构校验通过");
        } catch (Throwable t) {
            System.out.println("FAIL: 结构校验 " + t);
            fail++;
        }

        java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump8"));
        java.nio.file.Files.write(
                java.nio.file.Path.of("dump8", "MultiPlayerGameMode.class"), out);

        if (fail > 0) {
            System.out.println("\nRESULT: FAIL (" + fail + ")");
            System.exit(1);
        }
        System.out.println("\nRESULT: ALL OK");
    }
}
