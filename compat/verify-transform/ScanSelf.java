import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 扫描所有 mixin jar，找出"声明了 {@code self()} 且会被合并进 LivingEntity"的类。
 *
 * <p>背景：dual90 的字节码转储显示运行时 {@code LivingEntity} 上多了一个
 * <pre>
 *   private net.minecraft.world.entity.LivingEntity self() { aload_0; areturn; }
 * </pre>
 * 它遮蔽了 {@code ILivingEntityExtension} 的 {@code public default self()}，
 * 导致 {@code invokeinterface} 解析到 private 方法 → {@code AbstractMethodError}。
 *
 * <p>用法：{@code java ScanSelf <jar-or-dir>...}
 */
public final class ScanSelf {
    private static final String DESC = "()Lnet/minecraft/world/entity/LivingEntity;";

    public static void main(String[] args) throws Exception {
        List<File> jars = new ArrayList<>();
        for (String a : args) collect(new File(a), jars);
        System.out.println("scanning " + jars.size() + " jar(s)");

        for (File jar : jars) {
            try (ZipFile z = new ZipFile(jar)) {
                for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                    ZipEntry e = en.nextElement();
                    if (!e.getName().endsWith(".class")) continue;
                    byte[] b;
                    try (var in = z.getInputStream(e)) { b = in.readAllBytes(); }
                    ClassNode cn = new ClassNode();
                    try {
                        new ClassReader(b).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                    } catch (Throwable t) {
                        continue;
                    }
                    for (MethodNode mn : cn.methods) {
                        if (!"self".equals(mn.name) || !DESC.equals(mn.desc)) continue;
                        System.out.println("\n[HIT] " + jar.getName() + " :: " + cn.name.replace('/', '.'));
                        System.out.println("      access=" + Integer.toHexString(mn.access)
                                + " (" + accessText(mn.access) + ")");
                        System.out.println("      mixin=" + mixinTargets(cn));
                    }
                }
            } catch (Throwable t) {
                System.out.println("skip " + jar.getName() + ": " + t);
            }
        }
        System.out.println("\ndone");
    }

    private static void collect(File f, List<File> out) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) collect(k, out);
        } else if (f.getName().endsWith(".jar")) {
            out.add(f);
        }
    }

    private static String accessText(int a) {
        StringBuilder sb = new StringBuilder();
        if ((a & 0x1) != 0) sb.append("public ");
        if ((a & 0x2) != 0) sb.append("private ");
        if ((a & 0x4) != 0) sb.append("protected ");
        if ((a & 0x8) != 0) sb.append("static ");
        if ((a & 0x400) != 0) sb.append("abstract ");
        if ((a & 0x1000) != 0) sb.append("synthetic ");
        return sb.toString().trim();
    }

    private static String mixinTargets(ClassNode cn) {
        if (cn.visibleAnnotations == null) return "<none>";
        for (AnnotationNode an : cn.visibleAnnotations) {
            if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(an.desc)) continue;
            StringBuilder sb = new StringBuilder();
            if (an.values != null) {
                for (int i = 0; i + 1 < an.values.size(); i += 2) {
                    sb.append(an.values.get(i)).append('=').append(an.values.get(i + 1)).append(' ');
                }
            }
            return sb.toString().trim();
        }
        return "<not a mixin>";
    }
}
