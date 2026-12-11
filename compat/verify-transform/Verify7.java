import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * 离线校验 pick-item 桥接的两半。
 *
 * <p>背景：NeoForge 把 {@code BlockState.getCloneItemStack(LevelReader, BlockPos, boolean)}
 * patch 成 {@code (BlockPos, LevelReader, boolean, Player)}，Fabric 的
 * {@code @WrapOperation} 因此扫不到目标，抛 critical 注入错误让整个
 * {@code ServerGamePacketListenerImpl} 加载失败。
 *
 * <p>替代方案两半各查一次：
 * <ol>
 *   <li>{@code dropFabricPickItemBlockHandler}：只删 {@code onPickItemFromBlock}，
 *       同一个 mixin 里的另外三个方法必须原样还在；</li>
 *   <li>{@code injectPickItemBridge}：patched 类里必须出现一次
 *       {@code FabricPickItemBridge.override} + {@code CHECKCAST ItemStack}，
 *       且跳转指令数量不变（没有新分支目标，就不需要补帧）。</li>
 * </ol>
 */
public final class Verify7 {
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

    static MethodNode find(ClassNode cn, String name) {
        for (var mn : cn.methods) {
            if (mn.name.equals(name)) return mn;
        }
        return null;
    }

    static boolean structOk(byte[] bytes) {
        try {
            new ClassReader(bytes).accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
            return true;
        } catch (Throwable t) {
            System.out.println("  structure error: " + t);
            return false;
        }
    }

    public static void main(String[] a) throws Exception {
        int fail = 0;

        // ---------- 1. mixin 侧：删掉失效 handler ----------
        String mixinCls =
                "net/fabricmc/fabric/mixin/event/interaction/ServerGamePacketListenerImplMixin";
        byte[] mixinIn;
        try (ZipFile z = new ZipFile(a[0])) { mixinIn = read(z, mixinCls); }
        byte[] mixinOut = call("dropFabricPickItemBlockHandler", mixinIn);
        if (mixinOut == null) {
            System.out.println("FAIL: mixin transformer 未命中");
            System.exit(1);
        }
        var mb = new ClassNode();
        new ClassReader(mixinIn).accept(mb, 0);
        var ma = new ClassNode();
        new ClassReader(mixinOut).accept(ma, 0);
        System.out.println("mixin 方法数: " + mb.methods.size() + " -> " + ma.methods.size());

        if (find(ma, "onPickItemFromBlock") != null) {
            System.out.println("FAIL: onPickItemFromBlock 仍存在");
            fail++;
        } else {
            System.out.println("OK  : onPickItemFromBlock 已删除");
        }
        for (String keep : new String[] {"onPickItemFromEntity", "handleInteract", "tryPickItem"}) {
            if (find(ma, keep) == null) {
                System.out.println("FAIL: 误删了 " + keep);
                fail++;
            } else {
                System.out.println("OK  : " + keep + " 保留");
            }
        }
        if (!structOk(mixinOut)) {
            System.out.println("FAIL: mixin 结构校验失败");
            fail++;
        } else {
            System.out.println("OK  : mixin 结构校验通过");
        }

        // ---------- 2. patched 侧：注入桥 ----------
        String targetCls = "net/minecraft/server/network/ServerGamePacketListenerImpl";
        byte[] targetIn;
        try (ZipFile z = new ZipFile(a[1])) { targetIn = read(z, targetCls); }
        byte[] targetOut = call("injectPickItemBridge", targetIn);
        if (targetOut == null) {
            System.out.println("FAIL: pick-item transformer 未命中");
            System.exit(1);
        }
        var tb = new ClassNode();
        new ClassReader(targetIn).accept(tb, 0);
        var ta = new ClassNode();
        new ClassReader(targetOut).accept(ta, 0);

        var hb = find(tb, "handlePickItemFromBlock");
        var ha = find(ta, "handlePickItemFromBlock");
        if (hb == null || ha == null) {
            System.out.println("FAIL: 找不到 handlePickItemFromBlock");
            System.exit(1);
        }

        int jb = countJumps(hb);
        int ja = countJumps(ha);
        if (jb != ja) {
            System.out.println("FAIL: 跳转数变化 " + jb + " -> " + ja);
            fail++;
        } else {
            System.out.println("OK  : 跳转数不变 (" + ja + ")，未新增分支目标");
        }

        int overrideCalls = 0;
        int checkcasts = 0;
        for (var i = ha.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode c && "override".equals(c.name)
                    && "dev/mcloader/compat/dual/FabricPickItemBridge".equals(c.owner)) {
                overrideCalls++;
                var n = c.getNext();
                if (n instanceof TypeInsnNode t && t.getOpcode() == Opcodes.CHECKCAST
                        && "net/minecraft/world/item/ItemStack".equals(t.desc)) {
                    checkcasts++;
                }
            }
        }
        if (overrideCalls != 1) {
            System.out.println("FAIL: FabricPickItemBridge.override 调用 " + overrideCalls + " 次（应为 1）");
            fail++;
        } else {
            System.out.println("OK  : FabricPickItemBridge.override 调用 1 次");
        }
        if (checkcasts != 1) {
            System.out.println("FAIL: override 后缺 CHECKCAST ItemStack（会 VerifyError）");
            fail++;
        } else {
            System.out.println("OK  : override 后紧跟 CHECKCAST ItemStack");
        }
        if (!structOk(targetOut)) {
            System.out.println("FAIL: patched 类结构校验失败");
            fail++;
        } else {
            System.out.println("OK  : patched 类结构校验通过");
        }

        java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump7"));
        java.nio.file.Files.write(java.nio.file.Path.of("dump7",
                "ServerGamePacketListenerImplMixin.class"), mixinOut);
        java.nio.file.Files.write(java.nio.file.Path.of("dump7",
                "ServerGamePacketListenerImpl.class"), targetOut);

        if (fail > 0) {
            System.out.println("\nRESULT: FAIL (" + fail + ")");
            System.exit(1);
        }
        System.out.println("\nRESULT: ALL OK");
    }
}
