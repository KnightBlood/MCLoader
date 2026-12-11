import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * 离线校验 {@code ToolAgent#injectBlockBreakBridge}。
 *
 * <p>上一版在这里踩了两个坑，这个校验器就是为它们写的回归测试：
 * <ol>
 *   <li><b>帧缺失</b>：插入的 {@code IFEQ} 目标没有 stackmap frame，运行时
 *       {@code VerifyError: Expecting a stackmap frame at branch target 64}。
 *       所以这里断言：改写后 {@code destroyBlock} 的<b>跳转指令数量必须与原始一致</b>
 *       —— 没有新跳转目标，就不可能缺帧。</li>
 *   <li><b>逻辑错</b>：{@code IFEQ label} 紧跟 {@code label}，两个方向都落到取消块，
 *       等于无条件 {@code return false}。所以这里断言：改写后必须出现
 *       {@code beforeBlockBreak} 且紧跟 {@code ICONST_1 / IXOR / IOR}
 *       再接原有 {@code IFEQ}，即"把结果并进已有判断"而不是"另起分支"。</li>
 * </ol>
 */
public final class Verify6 {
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

    static MethodNode find(ClassNode cn, String name, String desc) {
        for (var mn : cn.methods) {
            if (mn.name.equals(name) && mn.desc.equals(desc)) return mn;
        }
        return null;
    }

    static int countJumps(MethodNode mn) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof JumpInsnNode) n++;
        }
        return n;
    }

    static int countCalls(MethodNode mn, String name) {
        int n = 0;
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode c && name.equals(c.name)) n++;
        }
        return n;
    }

    public static void main(String[] a) throws Exception {
        String cls = "net/minecraft/server/level/ServerPlayerGameMode";
        byte[] in;
        try (ZipFile z = new ZipFile(a[0])) { in = read(z, cls); }

        byte[] out = call("injectBlockBreakBridge", in);
        int fail = 0;
        if (out == null) {
            System.out.println("FAIL: transformer 没有命中（返回 null）");
            System.exit(1);
        }

        var before = new ClassNode();
        new ClassReader(in).accept(before, 0);
        var after = new ClassNode();
        new ClassReader(out).accept(after, 0);

        String desc = "(Lnet/minecraft/core/BlockPos;)Z";
        var mb = find(before, "destroyBlock", desc);
        var ma = find(after, "destroyBlock", desc);
        if (mb == null || ma == null) {
            System.out.println("FAIL: 找不到 destroyBlock(BlockPos)Z");
            System.exit(1);
        }

        // 1. 跳转指令数量不变 —— 没有新增跳转目标，就不可能缺帧
        int jb = countJumps(mb);
        int ja = countJumps(ma);
        if (jb != ja) {
            System.out.println("FAIL: 跳转指令数量变化 " + jb + " -> " + ja + "（新增跳转目标需要补帧）");
            fail++;
        } else {
            System.out.println("OK  : 跳转指令数量不变 (" + ja + ")，未新增分支目标");
        }

        // 2. Before / After 各注入一次
        int beforeCalls = countCalls(ma, "beforeBlockBreak");
        int afterCalls = countCalls(ma, "afterBlockBreak");
        if (beforeCalls != 1) {
            System.out.println("FAIL: beforeBlockBreak 注入 " + beforeCalls + " 次（应为 1）");
            fail++;
        } else {
            System.out.println("OK  : beforeBlockBreak 注入 1 次");
        }
        if (afterCalls != 2) {
            System.out.println("FAIL: afterBlockBreak 注入 " + afterCalls + " 次（应为 2，两个 return true 出口）");
            fail++;
        } else {
            System.out.println("OK  : afterBlockBreak 注入 2 次（两个 return true 出口）");
        }

        // 3. beforeBlockBreak 之后必须是 ICONST_1 / IXOR / IOR / IFEQ —— 合并进已有判断
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode c) || !"beforeBlockBreak".equals(c.name)) continue;
            var s1 = c.getNext();
            var s2 = s1 == null ? null : s1.getNext();
            var s3 = s2 == null ? null : s2.getNext();
            var s4 = s3 == null ? null : s3.getNext();
            boolean ok = s1 != null && s1.getOpcode() == Opcodes.ICONST_1
                    && s2 != null && s2.getOpcode() == Opcodes.IXOR
                    && s3 != null && s3.getOpcode() == Opcodes.IOR
                    && s4 instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IFEQ;
            if (!ok) {
                System.out.println("FAIL: beforeBlockBreak 之后不是 ICONST_1/IXOR/IOR/IFEQ 序列"
                        + "（说明又改成「另起分支」了）");
                fail++;
            } else {
                System.out.println("OK  : beforeBlockBreak -> ICONST_1/IXOR/IOR/IFEQ（合并进已有守卫）");
            }
        }

        // 4. 结构校验（CheckClassAdapter 走 MethodVisitor 模式，不解析外部类，
        //    所以不会有 ClassNotFoundException 噪声；能抓 maxStack/maxLocals 越界）
        var sw = new StringWriter();
        try {
            var cw = new ClassWriter(0);
            var checker = new CheckClassAdapter(cw, false);
            new ClassReader(out).accept(checker, 0);
        } catch (Throwable t) {
            sw.write("EXCEPTION: " + t + "\n");
        }
        String r = sw.toString().trim();
        if (!r.isEmpty()) {
            System.out.println("FAIL: 结构校验\n" + r);
            fail++;
        } else {
            System.out.println("OK  : CheckClassAdapter 结构校验通过");
        }

        java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump6"));
        java.nio.file.Files.write(
                java.nio.file.Path.of("dump6", "ServerPlayerGameMode.class"), out);

        // 打印改写后的 destroyBlock，便于人工核对
        System.out.println("\n--- 改写后 destroyBlock 指令 ---");
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() < 0) continue;
            String d;
            if (i instanceof MethodInsnNode c) {
                d = "INVOKE " + c.owner + "." + c.name;
            } else if (i instanceof org.objectweb.asm.tree.FieldInsnNode f) {
                d = "FIELD " + f.name;
            } else if (i instanceof org.objectweb.asm.tree.VarInsnNode v) {
                d = "VAR" + v.getOpcode() + " " + v.var;
            } else if (i instanceof JumpInsnNode j) {
                d = "JUMP op" + j.getOpcode();
            } else {
                d = "OP" + i.getOpcode();
            }
            System.out.println("  " + d);
        }

        if (fail > 0) {
            System.out.println("\nRESULT: FAIL (" + fail + ")");
            System.exit(1);
        }
        System.out.println("\nRESULT: ALL OK");
    }
}
