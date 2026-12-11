import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import dev.mcloader.compat.mixin.InjectionRemapTable;
import dev.mcloader.compat.mixin.MixinInjectionRewriter;

/**
 * 离线校验 Rule 15p：{@code SectionCompilerMixin} 的重载消歧。
 *
 * <p>背景：安装版 fabric-api 0.169.0+26.3 的
 * {@code block.render.SectionCompilerMixin} 把注入注解写成
 * {@code method = ["compile"]}（无描述符）。NeoForge 26.3.0.119 的
 * {@code SectionCompiler} 有两个 {@code compile} 重载：
 * <ul>
 *   <li>4 参 —— 只是 {@code return compile(..., List.of())} 的纯委托，
 *       方法体里既没有 {@code BlockPos.betweenClosed} 也没有
 *       {@code ModelBlockRenderer.tesselateBlock}；</li>
 *   <li>5 参 —— 真正的循环体，两个 {@code @At} 锚点都在这里。</li>
 * </ul>
 * Mixin 按名匹配只命中 4 参那个，于是 {@code @Inject} 报
 * {@code (0/1) succeeded, Scanned 0 target(s)} 并抛 critical injection failure。
 *
 * <p>本校验做三件事：
 * <ol>
 *   <li>确认改写前注解里 {@code method} 确实是裸 {@code "compile"}（复现根因）；</li>
 *   <li>确认改写后 {@code method} 变成 5 参完整描述符（两个 handler 都要）；</li>
 *   <li>确认 5 参方法里 {@code betweenClosed} 与 {@code tesselateBlock} 各出现一次，
 *       而 4 参方法里一次都没有 —— 证明描述符选的是对的那个。</li>
 * </ol>
 *
 * <p>用法：{@code java Verify9 <fabric-renderer-api-v1.jar> <patched-mc.jar> <remap.properties>}
 */
public final class Verify9 {
    private static final String MIXIN = "net/fabricmc/fabric/mixin/client/renderer/block/render/SectionCompilerMixin";

    private static final String DESC_4 =
            "(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
                    + "Lcom/mojang/blaze3d/vertex/VertexSorting;"
                    + "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;)"
                    + "Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;";

    private static final String DESC_5 =
            "(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
                    + "Lcom/mojang/blaze3d/vertex/VertexSorting;"
                    + "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)"
                    + "Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;";

    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: Verify9 <renderer-api-jar> <patched-mc-jar> <remap.properties>");
            System.exit(2);
        }

        // ---------- 1. 取原始 mixin 字节码 ----------
        byte[] raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry(MIXIN + ".class");
            if (e == null) throw new IllegalStateException("missing " + MIXIN + " in " + args[0]);
            try (var in = z.getInputStream(e)) { raw = in.readAllBytes(); }
        }

        ClassNode before = new ClassNode();
        new ClassReader(raw).accept(before, 0);

        String beforeValue = methodAttr(before, "beforeLoopCompile");
        System.out.println("[before] beforeLoopCompile.method = " + beforeValue);
        check("改写前应为裸 \"compile\"（根因复现）", "compile".equals(beforeValue));

        // ---------- 2. 跑改写 ----------
        var table = InjectionRemapTable.load(Path.of(args[2]));
        var log = new ArrayList<String>();
        int changed = MixinInjectionRewriter.rewrite(before, table, log);
        System.out.println("[rewrite] changed=" + changed);
        for (String s : log) System.out.println("          " + s);
        check("至少改写了 2 处", changed >= 2);

        // ---------- 3. 断言 method 变成 5 参描述符 ----------
        for (String handler : new String[] { "beforeLoopCompile", "tesselateBlockProxy" }) {
            String value = methodAttr(before, handler);
            System.out.println("[after ] " + handler + ".method = " + value);
            check(handler + " 应被钉到 5 参 compile", ("compile" + DESC_5).equals(value));
        }

        // ---------- 4. handler 描述符与局部变量槽 ----------
        // NeoForge 的 5 参 compile 多一个 List 形参，handler 必须同步加；
        // 方法体里的 aload 槽位也要整体后移。
        MethodNode handler = null;
        for (MethodNode mn : before.methods) {
            if (mn.name.equals("beforeLoopCompile")) { handler = mn; break; }
        }
        if (handler == null) throw new IllegalStateException("missing beforeLoopCompile");
        String expectedDesc = "(Lnet/minecraft/core/SectionPos;"
                + "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
                + "Lcom/mojang/blaze3d/vertex/VertexSorting;"
                + "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;"
                + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;"
                + "Ljava/util/Map;"
                + "Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;"
                + "Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;)V";
        System.out.println("[after ] beforeLoopCompile.desc = " + handler.desc);
        check("handler 描述符应插入 Ljava/util/List;", expectedDesc.equals(handler.desc));
        check("maxLocals 应 >= 10（槽位后移后仍需容纳 altQuadOutput）", handler.maxLocals >= 10);

        // aload 槽位：builders 仍是 4；原 6/7/8 -> 7/8/9
        var slots = new java.util.TreeSet<Integer>();
        for (var insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof org.objectweb.asm.tree.VarInsnNode vn
                    && vn.getOpcode() == org.objectweb.asm.Opcodes.ALOAD) {
                slots.add(vn.var);
            }
        }
        System.out.println("[after ] beforeLoopCompile aload slots = " + slots);
        check("builders 仍读槽 4", slots.contains(4));
        check("startedLayers 移到槽 7", slots.contains(7));
        check("altBlockRenderer 移到槽 8", slots.contains(8));
        check("altQuadOutput 移到槽 9", slots.contains(9));
        check("不再引用旧槽 6/8 的旧含义（6 只可能是 CIR，不出现）", !slots.contains(6));

        // 参数注解数组必须与新形参个数（9）对齐，否则 MixinExtras SugarInjector 越界。
        // 旧数组长度 8（0..7），新增的 List 落在形参 4，@Share 从 7/8 挪到 8/9。
        var invisible = handler.invisibleParameterAnnotations;
        int len = invisible == null ? -1 : invisible.length;
        System.out.println("[after ] invisibleParameterAnnotations.length = " + len);
        check("参数注解数组长度应为 9（与形参个数一致）", len == 9);
        if (len == 9) {
            check("形参 4（新增的 List）应无注解", invisible[4] == null);
            check("形参 5（CIR）应无注解", invisible[5] == null);
            // 旧数组：5=@Local(startedLayers) 6=@Share(altBlockRenderer) 7=@Share(altQuadOutput)
            // 新数组在形参 4 插入 List，三者整体后移一位 -> 6/7/8
            check("形参 6 应是 @Local(startedLayers)",
                    hasAnnotation(invisible[6], "Lcom/llamalad7/mixinextras/sugar/Local;", "startedLayers"));
            check("形参 7 应是 @Share(altBlockRenderer)",
                    hasAnnotation(invisible[7], "Lcom/llamalad7/mixinextras/sugar/Share;", "altBlockRenderer"));
            check("形参 8 应是 @Share(altQuadOutput)",
                    hasAnnotation(invisible[8], "Lcom/llamalad7/mixinextras/sugar/Share;", "altQuadOutput"));
        }

        // ---------- 5. 反证：两个锚点只在 5 参方法里 ----------
        ClassNode target = new ClassNode();
        try (ZipFile z = new ZipFile(args[1])) {
            var e = z.getEntry("net/minecraft/client/renderer/chunk/SectionCompiler.class");
            if (e == null) throw new IllegalStateException("missing SectionCompiler in " + args[1]);
            try (var in = z.getInputStream(e)) {
                new ClassReader(in.readAllBytes()).accept(target, 0);
            }
        }

        MethodNode m4 = find(target, "compile", DESC_4);
        MethodNode m5 = find(target, "compile", DESC_5);
        if (m4 == null || m5 == null) {
            System.out.println("[FAIL] 找不到 compile 重载（4参=" + (m4 != null) + ", 5参=" + (m5 != null) + "）");
            failures++;
        } else {
            int c4 = countCall(m4, "betweenClosed") + countCall(m4, "tesselateBlock");
            int c5 = countCall(m5, "betweenClosed") + countCall(m5, "tesselateBlock");
            System.out.println("[target] 4 参 compile: 锚点命中 " + c4 + " 个");
            System.out.println("[target] 5 参 compile: 锚点命中 " + c5 + " 个");
            check("4 参 compile 不应含任何锚点（否则描述符选错也看不出来）", c4 == 0);
            check("5 参 compile 应含 betweenClosed + tesselateBlock 共 2 个锚点", c5 == 2);
        }

        System.out.println(failures == 0 ? "\n[OK] Verify9 全部通过" : "\n[FAIL] " + failures + " 项断言失败");
        if (failures != 0) System.exit(1);
    }

    /** 取注入注解上的 {@code method} 第一个值。 */
    private static String methodAttr(ClassNode cn, String handler) {
        for (MethodNode mn : cn.methods) {
            if (!mn.name.equals(handler)) continue;
            List<AnnotationNode> all = new ArrayList<>();
            if (mn.visibleAnnotations != null) all.addAll(mn.visibleAnnotations);
            if (mn.invisibleAnnotations != null) all.addAll(mn.invisibleAnnotations);
            for (AnnotationNode an : all) {
                if (an.values == null) continue;
                for (int i = 0; i + 1 < an.values.size(); i += 2) {
                    if (!"method".equals(an.values.get(i))) continue;
                    Object v = an.values.get(i + 1);
                    if (v instanceof List<?> list && !list.isEmpty()) {
                        return String.valueOf(list.get(0));
                    }
                }
            }
        }
        return null;
    }

    private static MethodNode find(ClassNode cn, String name, String desc) {
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(name) && mn.desc.equals(desc)) return mn;
        }
        return null;
    }

    /** 该形参注解列表里是否有指定注解且其 name/value 含 expected（值可能是 String 或 String[]）。 */
    private static boolean hasAnnotation(java.util.List<AnnotationNode> list, String desc, String expected) {
        if (list == null) return false;
        for (AnnotationNode an : list) {
            if (!desc.equals(an.desc) || an.values == null) continue;
            for (int i = 0; i + 1 < an.values.size(); i += 2) {
                Object v = an.values.get(i + 1);
                // @Local(name = "x") 编译成 String[]，@Share("x") 编译成 String
                if (v instanceof java.util.List<?> arr) {
                    for (Object o : arr) {
                        if (expected.equals(String.valueOf(o))) return true;
                    }
                } else if (expected.equals(String.valueOf(v))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int countCall(MethodNode mn, String name) {        int n = 0;
        for (var insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals(name)) n++;
        }
        return n;
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  [ok]   " : "  [FAIL] ") + what);
        if (!ok) failures++;
    }
}
