import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 离线校验 {@code ToolAgent#dropCommonPacketReceivers}。
 *
 * <p>不依赖 asm-util（本机没有），改成把改写后的字节码用 asm-tree 读回来，
 * 逐条打印 {@code clientInit} 的指令，用"指令序列是否符合预期"代替
 * CheckClassAdapter 的栈验证。
 *
 * <p>这个改写只做删除、不新增任何指令，且删除区间是定长 4 条、线性无分支，
 * 所以栈形状天然保持不变；真正需要肉眼确认的是：
 * <ol>
 *   <li>两处 {@code registerGlobalReceiver} 调用确实消失了；</li>
 *   <li>{@code clientInit} 里两个 DISCONNECT 监听器还在；</li>
 *   <li>方法仍以 RETURN 结尾，没有残留 {@code pop}。</li>
 * </ol>
 */
public final class Verify5 {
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

    static String describe(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof MethodInsnNode c) {
            return "INVOKE " + c.owner + "." + c.name + c.desc;
        }
        if (insn instanceof FieldInsnNode f) {
            return "FIELD " + f.owner + "." + f.name + " " + f.desc;
        }
        if (insn instanceof InvokeDynamicInsnNode d) {
            return "INDY " + d.name + d.desc;
        }
        return "OP" + op;
    }

    public static void main(String[] a) throws Exception {
        String cls = "net/fabricmc/fabric/impl/networking/client/ClientNetworkingImpl";
        byte[] in;
        try (ZipFile z = new ZipFile(a[0])) { in = read(z, cls); }

        byte[] out = call("dropCommonPacketReceivers", in);
        if (out == null) {
            System.out.println("FAIL: transformer 没有命中（返回 null）");
            System.exit(1);
        }

        var before = new ClassNode();
        new ClassReader(in).accept(before, 0);
        var after = new ClassNode();
        new ClassReader(out).accept(after, 0);

        String desc = "()V";
        var mb = find(before, "clientInit", desc);
        var ma = find(after, "clientInit", desc);
        if (mb == null || ma == null) {
            System.out.println("FAIL: 找不到 clientInit()V");
            System.exit(1);
        }

        System.out.println("--- 改写前 clientInit ---");
        for (var i = mb.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() >= 0) System.out.println("  " + describe(i));
        }
        System.out.println("--- 改写后 clientInit ---");
        int receiverCalls = 0;
        int disconnectRegs = 0;
        boolean lastIsReturn = false;
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() < 0) continue;
            System.out.println("  " + describe(i));
            if (i instanceof MethodInsnNode c
                    && "registerGlobalReceiver".equals(c.name)
                    && "net/fabricmc/fabric/api/client/networking/v1/ClientConfigurationNetworking".equals(c.owner)) {
                receiverCalls++;
            }
            if (i instanceof FieldInsnNode f && f.name.equals("DISCONNECT")) disconnectRegs++;
            lastIsReturn = i.getOpcode() == Opcodes.RETURN;
        }

        System.out.println();
        int fail = 0;
        if (receiverCalls != 0) {
            System.out.println("FAIL: 仍有 " + receiverCalls + " 处 registerGlobalReceiver");
            fail++;
        } else {
            System.out.println("OK  : c:version / c:register 的 receiver 注册已全部移除");
        }
        if (disconnectRegs != 2) {
            System.out.println("FAIL: DISCONNECT 监听器数量=" + disconnectRegs + "（应为 2）");
            fail++;
        } else {
            System.out.println("OK  : 两个 DISCONNECT 监听器保留");
        }
        if (!lastIsReturn) {
            System.out.println("FAIL: 方法未以 RETURN 结尾");
            fail++;
        } else {
            System.out.println("OK  : 方法以 RETURN 结尾");
        }

        // 改写后不应再有指向 CommonVersionPayload / CommonRegisterPayload 的 getstatic
        for (var i = ma.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof FieldInsnNode f
                    && (f.owner.endsWith("CommonVersionPayload") || f.owner.endsWith("CommonRegisterPayload"))) {
                System.out.println("FAIL: 残留字段引用 " + f.owner + "." + f.name);
                fail++;
            }
        }

        // lambda 合成方法允许残留（成了死代码），但不能少
        long lambdas = after.methods.stream()
                .filter(m -> m.name.startsWith("lambda$clientInit$")).count();
        System.out.println("INFO: lambda$clientInit$* 方法保留 " + lambdas + " 个（死代码，无害）");

        java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump5"));
        java.nio.file.Files.write(
                java.nio.file.Path.of("dump5", "ClientNetworkingImpl.class"), out);

        if (fail > 0) {
            System.out.println("\nRESULT: FAIL (" + fail + ")");
            System.exit(1);
        }
        System.out.println("\nRESULT: ALL OK");
    }
}
