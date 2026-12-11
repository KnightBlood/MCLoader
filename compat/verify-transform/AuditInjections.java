import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 静态审计：把所有 Fabric mixin 的 {@code @At} 目标，与 NeoForge patched 类的真实
 * 方法/字段签名比对，一次性列出"注定 Scanned 0 target(s)"的注入点。
 *
 * <h2>为什么需要它</h2>
 * NeoForge 26.3 直接 patch Minecraft 字节码，改签名、换调用、删调用都很常见。
 * Fabric mixin 的 {@code @At} 描述符一旦对不上，Mixin 就抛 critical injection error
 * 让目标类加载失败——而失败点在**运行时某个类第一次被加载**时才暴露，
 * 一轮启动只能发现一个，一次两分钟。
 *
 * <p>这个工具把"发现"这一步挪到离线：扫一遍所有 mixin jar，对每条
 * {@code INVOKE}/{@code FIELD}/{@code NEW} 目标去 patched jar 里查，
 * 查不到就是悬空点。之后按清单逐个决定 remap / DROP+bridge，不再靠撞。
 *
 * <p>用法：
 * <pre>
 *   java AuditInjections &lt;patched-jar&gt;[,&lt;patched-jar&gt;...] &lt;mixin-jar&gt;[,&lt;mixin-jar&gt;...]
 * </pre>
 * 输出按 mixin 类分组，每条给出 handler、注入器类型、悬空的 target 原文。
 */
public final class AuditInjections {

    /** 带 {@code @At} 的注入注解（与 MixinInjectionRewriter 的白名单一致，另加 ModifyArgs）。 */
    private static final Set<String> INJECTORS = Set.of(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");

    /** 这些 @At 值不需要 target。 */
    private static final Set<String> NO_TARGET = Set.of(
            "HEAD", "RETURN", "TAIL", "INVOKE_ASSIGN", "CONSTANT");

    record Member(String name, String desc) {}

    /** owner 内部名 -> 该类的成员集合；null 值表示"类不存在"。 */
    private static final Map<String, Set<Member>> MEMBERS = new HashMap<>();
    private static final Map<String, ZipFile> JARS = new HashMap<>();

    static Set<Member> membersOf(String internalName) {
        if (MEMBERS.containsKey(internalName)) {
            return MEMBERS.get(internalName);
        }
        Set<Member> out = null;
        for (var jar : JARS.values()) {
            var entry = jar.getEntry(internalName + ".class");
            if (entry == null) {
                continue;
            }
            try (var in = jar.getInputStream(entry)) {
                var cn = new ClassNode();
                new ClassReader(in.readAllBytes()).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                out = new LinkedHashSet<>();
                for (MethodNode m : cn.methods) {
                    out.add(new Member(m.name, m.desc));
                }
                for (FieldNode f : cn.fields) {
                    out.add(new Member(f.name, f.desc));
                }
                // 继承来的方法也算"存在"，否则会把合法的父类调用误报。
                // 这里只做一层父类展开，够用且不会递归到 JDK。
                if (cn.superName != null && !"java/lang/Object".equals(cn.superName)) {
                    var parent = membersOf(cn.superName);
                    if (parent != null) {
                        out.addAll(parent);
                    }
                }
                if (cn.interfaces != null) {
                    for (var itf : cn.interfaces) {
                        var m = membersOf(itf);
                        if (m != null) {
                            out.addAll(m);
                        }
                    }
                }
                break;
            } catch (Exception e) {
                out = null;
            }
        }
        MEMBERS.put(internalName, out);
        return out;
    }

    /** {@code Lowner;name(desc)ret} 或 {@code Lowner;name:Ldesc;} -> owner / name / desc。 */
    record Target(String owner, String name, String desc, boolean field) {}

    static Target parse(String raw) {
        if (raw == null || !raw.startsWith("L")) {
            return null;
        }
        int semi = raw.indexOf(';');
        if (semi < 0) {
            return null;
        }
        String owner = raw.substring(1, semi);
        String rest = raw.substring(semi + 1);
        if (rest.isEmpty()) {
            return null;
        }
        if (rest.indexOf('(') >= 0) {
            int paren = rest.indexOf('(');
            return new Target(owner, rest.substring(0, paren), rest.substring(paren), false);
        }
        int colon = rest.indexOf(':');
        if (colon >= 0) {
            return new Target(owner, rest.substring(0, colon), rest.substring(colon + 1), true);
        }
        return null;
    }

    static void walk(AnnotationNode an, String mixinClass, String handler, String injector,
                     List<String> problems) {
        if (an.values == null) {
            return;
        }
        for (int i = 0; i + 1 < an.values.size(); i += 2) {
            String key = String.valueOf(an.values.get(i));
            Object val = an.values.get(i + 1);
            if (!"at".equals(key) && !"ats".equals(key)) {
                continue;
            }
            List<AnnotationNode> ats = new ArrayList<>();
            if (val instanceof AnnotationNode node) {
                ats.add(node);
            } else if (val instanceof List<?> list) {
                for (var item : list) {
                    if (item instanceof AnnotationNode node) {
                        ats.add(node);
                    }
                }
            }
            for (var at : ats) {
                checkAt(at, mixinClass, handler, injector, problems);
            }
        }
    }

    /** JDK 接口/父类上的方法；目标类即使只实现接口也能调到，不算缺失。 */
    private static final Set<String> JDK_METHODS = Set.of(
            "iterator", "spliterator", "forEach", "stream", "parallelStream",
            "equals", "hashCode", "toString", "getClass", "clone", "compareTo");

    static void checkAt(AnnotationNode at, String mixinClass, String handler, String injector,
                        List<String> problems) {
        String value = "INVOKE";
        String target = null;
        if (at.values != null) {
            for (int i = 0; i + 1 < at.values.size(); i += 2) {
                String k = String.valueOf(at.values.get(i));
                Object v = at.values.get(i + 1);
                if ("value".equals(k) && v instanceof String s) {
                    value = s;
                } else if ("target".equals(k) && v instanceof String s) {
                    target = s;
                }
            }
        }
        if (NO_TARGET.contains(value)) {
            return;
        }
        Target t = parse(target);
        if (t == null) {
            return;
        }
        // 只审 Minecraft / NeoForge 自己的类：JDK 与第三方库不会因为 NeoForge 的 patch 变签名，
        // 而把它们全塞进 classpath 又会引入海量误报。
        if (!t.owner().startsWith("net/minecraft/") && !t.owner().startsWith("net/neoforged/")) {
            return;
        }
        if (JDK_METHODS.contains(t.name())) {
            return;
        }
        Set<Member> members = membersOf(t.owner());
        if (members == null) {
            problems.add(String.format("%s#%s [%s] owner 类不存在: %s", mixinClass, handler, value, t.owner()));
            return;
        }
        if (!members.contains(new Member(t.name(), t.desc()))) {
            problems.add(String.format("%s#%s [%s] 目标缺失: %s.%s%s%s",
                    mixinClass, handler, value, t.owner().replace('/', '.'),
                    t.name(), t.field() ? ":" : "", t.desc()));
        }
    }

    public static void main(String[] args) throws Exception {
        for (var spec : args[0].split(",")) {
            JARS.put(spec, new ZipFile(spec));
        }

        var problems = new TreeMap<String, List<String>>();
        int scanned = 0;
        int injectors = 0;

        for (var spec : args[1].split(",")) {
            File f = new File(spec);
            if (!f.isFile()) {
                System.err.println("skip (not a file): " + spec);
                continue;
            }
            try (var jar = new ZipFile(f)) {
                Enumeration<? extends ZipEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (!entry.getName().endsWith(".class") || entry.getName().contains("$")) {
                        continue;
                    }
                    byte[] bytes;
                    try (var in = jar.getInputStream(entry)) {
                        bytes = in.readAllBytes();
                    }
                    var cn = new ClassNode();
                    try {
                        new ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                    } catch (Exception e) {
                        continue;
                    }
                    boolean isMixin = false;
                    if (cn.invisibleAnnotations != null) {
                        for (var a : cn.invisibleAnnotations) {
                            if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc)) {
                                isMixin = true;
                            }
                        }
                    }
                    if (!isMixin) {
                        continue;
                    }
                    scanned++;
                    for (var m : cn.methods) {
                        for (var list : new List<?>[] {m.visibleAnnotations, m.invisibleAnnotations}) {
                            if (list == null) {
                                continue;
                            }
                            for (var item : list) {
                                if (!(item instanceof AnnotationNode an) || !INJECTORS.contains(an.desc)) {
                                    continue;
                                }
                                injectors++;
                                var local = new ArrayList<String>();
                                walk(an, cn.name.replace('/', '.'), m.name, an.desc, local);
                                if (!local.isEmpty()) {
                                    problems.computeIfAbsent(
                                            cn.name.replace('/', '.'), k -> new ArrayList<>()).addAll(local);
                                }
                            }
                        }
                    }
                }
            }
        }

        System.out.println("扫描 mixin 类 " + scanned + " 个，带 @At 的注入方法 " + injectors + " 个");
        System.out.println();
        int total = 0;
        for (var e : problems.entrySet()) {
            System.out.println("=== " + e.getKey());
            for (var line : e.getValue()) {
                System.out.println("  " + line);
                total++;
            }
        }
        System.out.println();
        System.out.println("悬空注入点合计: " + total);
    }
}
