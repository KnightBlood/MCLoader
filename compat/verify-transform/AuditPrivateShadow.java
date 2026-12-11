import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 专项审计：<b>mixin 合并进来的 private 方法遮蔽 NeoForge 扩展接口的 default 方法</b>。
 *
 * <p>这个 bug 类的完整形态（dual89 实测踩中，导致 {@code AbstractMethodError}）：
 * <ol>
 *   <li>NeoForge 在 {@code net.neoforged.neoforge.common.extensions} 下给游戏类定义了
 *       一批 {@code I*Extension} 接口，里面有 {@code public default} 方法；</li>
 *   <li>Fabric 的某个 mixin 声明了同签名的 <b>private</b> 辅助方法
 *       （如 {@code fabric-entity-events-v1} → {@code effect.LivingEntityMixin}
 *       里的 {@code private LivingEntity self()}）；</li>
 *   <li>Mixin 把 mixin 类的所有方法（含 private）合并进目标类，于是目标类上出现
 *       一个 private 的同签名方法；</li>
 *   <li>纯 Fabric 环境里没有这些接口，不会冲突；双加载器下两者撞车，
 *       JVM 的 {@code lookup_instance_method_in_klasses(..., Klass::find_private)}
 *       优先命中父类链上的 private 方法，而 private 方法不能作为
 *       {@code invokeinterface} 的实现 → {@code AbstractMethodError}。</li>
 * </ol>
 *
 * <p>反射 {@code getMethod} 走的是接口 default，所以这种问题在运行期诊断里
 * 看起来"一切正常"，只能靠字节码层面的审计提前发现。
 *
 * <p>用法：{@code java AuditPrivateShadow <neoforge-universal.jar> <patched-mc.jar> <jar-or-dir>...}
 */
public final class AuditPrivateShadow {
    private static final String EXT_PKG = "net/neoforged/neoforge/common/extensions/";

    /** 类名 -> 直接父类 + 直接接口（只记结构，不读代码）。 */
    private static final Map<String, String[]> HIERARCHY = new HashMap<>();
    /** 接口名 -> (name + desc) 的 default 方法集合。 */
    private static final Map<String, Set<String>> DEFAULTS = new LinkedHashMap<>();

    private static int reported;

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: AuditPrivateShadow <neoforge-universal.jar> <patched-mc.jar> <jar-or-dir>...");
            System.exit(2);
        }
        indexNeoForge(args[0]);
        indexHierarchy(args[1]);

        System.out.println("extension interfaces with defaults: " + DEFAULTS.size()
                + "  |  default methods total: "
                + DEFAULTS.values().stream().mapToInt(Set::size).sum());
        System.out.println("classes indexed: " + HIERARCHY.size());
        System.out.println();

        List<File> jars = new ArrayList<>();
        for (int i = 2; i < args.length; i++) collect(new File(args[i]), jars);
        System.out.println("scanning " + jars.size() + " mixin jar(s)...");
        for (File jar : jars) scanJar(jar);

        System.out.println();
        System.out.println(reported == 0
                ? "[OK] 未发现 private 遮蔽 default 的情况"
                : "[WARN] 命中 " + reported + " 处，需要逐个判断是否会真的被调用");
    }

    // ---------------------------------------------------------------- 索引

    private static void indexNeoForge(String jarPath) throws Exception {
        try (ZipFile z = new ZipFile(jarPath)) {
            for (var en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.startsWith(EXT_PKG) || !n.endsWith(".class") || n.contains("$")) continue;
                ClassNode cn = read(z, e);
                if (cn == null || (cn.access & Opcodes.ACC_INTERFACE) == 0) continue;
                Set<String> sigs = new HashSet<>();
                for (MethodNode mn : cn.methods) {
                    boolean isDefault = (mn.access & Opcodes.ACC_ABSTRACT) == 0
                            && (mn.access & Opcodes.ACC_STATIC) == 0
                            && (mn.access & Opcodes.ACC_PRIVATE) == 0;
                    if (isDefault) sigs.add(mn.name + mn.desc);
                }
                if (!sigs.isEmpty()) DEFAULTS.put(cn.name, sigs);
            }
        }
    }

    private static void indexHierarchy(String jarPath) throws Exception {
        try (ZipFile z = new ZipFile(jarPath)) {
            for (var en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                ClassNode cn = read(z, e);
                if (cn == null) continue;
                String[] ifaces = cn.interfaces == null ? new String[0] : cn.interfaces.toArray(new String[0]);
                String[] rec = new String[ifaces.length + 1];
                rec[0] = cn.superName;
                System.arraycopy(ifaces, 0, rec, 1, ifaces.length);
                HIERARCHY.put(cn.name, rec);
            }
        }
    }

    /** 从 {@code start} 出发，收集它（含父类链）实现的所有接口，含父接口。 */
    private static Set<String> allInterfaces(String start) {
        Set<String> out = new HashSet<>();
        Set<String> seen = new HashSet<>();
        String cur = start;
        while (cur != null && seen.add(cur)) {
            String[] rec = HIERARCHY.get(cur);
            if (rec == null) break;
            for (int i = 1; i < rec.length; i++) {
                collectInterface(rec[i], out);
            }
            cur = rec[0];
        }
        return out;
    }

    private static void collectInterface(String iface, Set<String> out) {
        if (iface == null || !out.add(iface)) return;
        String[] rec = HIERARCHY.get(iface);
        if (rec == null) return;
        for (int i = 1; i < rec.length; i++) collectInterface(rec[i], out);
    }

    // ---------------------------------------------------------------- 扫描

    private static void scanJar(File jar) {
        try (ZipFile z = new ZipFile(jar)) {
            for (var en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                ClassNode cn = read(z, e);
                if (cn == null) continue;
                List<String> targets = mixinTargets(cn);
                if (targets.isEmpty()) continue;
                for (MethodNode mn : cn.methods) {
                    if ((mn.access & Opcodes.ACC_PRIVATE) == 0) continue;
                    String sig = mn.name + mn.desc;
                    for (String t : targets) {
                        for (String iface : allInterfaces(t)) {
                            Set<String> defaults = DEFAULTS.get(iface);
                            if (defaults == null || !defaults.contains(sig)) continue;
                            reported++;
                            System.out.println("[HIT] " + cn.name.replace('/', '.'));
                            System.out.println("      jar     : " + jar.getName());
                            System.out.println("      target  : " + t.replace('/', '.'));
                            System.out.println("      shadow  : private " + mn.name + mn.desc);
                            System.out.println("      iface   : " + iface.replace('/', '.')
                                    + "  (public default 同签名)");
                            System.out.println();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            System.out.println("skip " + jar.getName() + ": " + t);
        }
    }

    private static List<String> mixinTargets(ClassNode cn) {
        List<String> out = new ArrayList<>();
        readMixin(cn.visibleAnnotations, out);
        readMixin(cn.invisibleAnnotations, out);
        return out;
    }

    private static void readMixin(List<AnnotationNode> anns, List<String> out) {
        if (anns == null) return;
        for (AnnotationNode an : anns) {
            if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(an.desc) || an.values == null) continue;
            for (int i = 0; i + 1 < an.values.size(); i += 2) {
                Object key = an.values.get(i);
                if (!"value".equals(key) && !"targets".equals(key)) continue;
                Object v = an.values.get(i + 1);
                if (v instanceof List<?> list) {
                    for (Object o : list) addTarget(o, out);
                } else {
                    addTarget(v, out);
                }
            }
        }
    }

    private static void addTarget(Object o, List<String> out) {
        if (o instanceof Type t) {
            out.add(t.getInternalName());
        } else if (o instanceof String s) {
            out.add(s.replace('.', '/'));
        }
    }

    // ---------------------------------------------------------------- 工具

    private static ClassNode read(ZipFile z, ZipEntry e) {
        try (var in = z.getInputStream(e)) {
            byte[] b = in.readAllBytes();
            ClassNode cn = new ClassNode();
            new ClassReader(b).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return cn;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void collect(File f, List<File> out) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) collect(k, out);
        } else if (f.getName().endsWith(".jar")) {
            out.add(f);
        }
    }
}
