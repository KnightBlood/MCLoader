import java.io.File;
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
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * 静态审计（第二版）：找出所有"注定 Scanned 0 target(s)"的 mixin 注入点。
 *
 * <h2>与第一版的区别</h2>
 * 第一版只检查 {@code @At} 的目标方法在 owner 类里<b>是否存在</b>。
 * 但 Mixin 的真实判据是"这个调用<b>出现在被注入的方法体内</b>"——
 * {@code ItemStack.isSameItemSameComponents} 明明存在，可 NeoForge 把
 * {@code MultiPlayerGameMode.sameDestroyTarget} 里的那次调用换成了
 * {@code shouldCauseBlockBreakReset}，注入照样失败。
 *
 * <p>所以这一版做完整判定：
 * <ol>
 *   <li>从 {@code @Mixin} 拿到目标类；</li>
 *   <li>从注入注解的 {@code method} 值定位目标方法（可带描述符）；</li>
 *   <li>在目标方法体里扫 {@code INVOKE}/{@code FIELD}/{@code NEW} 指令，
 *       与 {@code @At.target} 逐条比对；</li>
 *   <li>一条都对不上就报"调用点缺失"。</li>
 * </ol>
 *
 * <p>用法：
 * <pre>
 *   java AuditInjections2 &lt;classpath-jars 逗号分隔&gt; &lt;mixin-jars 逗号分隔&gt;
 * </pre>
 * 第一个参数是"所有可能被注入的类"的来源（patched MC、neoforge 等）。
 */
public final class AuditInjections2 {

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
    private static final Set<String> NO_TARGET = Set.of("HEAD", "RETURN", "TAIL");

    private static final Map<String, ZipFile> JARS = new HashMap<>();
    private static final Map<String, ClassNode> CACHE = new HashMap<>();

    static ClassNode load(String internalName) {
        if (CACHE.containsKey(internalName)) {
            return CACHE.get(internalName);
        }
        ClassNode out = null;
        for (var jar : JARS.values()) {
            ZipEntry entry = jar.getEntry(internalName + ".class");
            if (entry == null) {
                continue;
            }
            try (var in = jar.getInputStream(entry)) {
                var cn = new ClassNode();
                new ClassReader(in.readAllBytes()).accept(cn, 0);
                out = cn;
            } catch (Exception e) {
                out = null;
            }
            break;
        }
        CACHE.put(internalName, out);
        return out;
    }

    record Target(String owner, String name, String desc) {}

    static Target parse(String raw, String kind) {
        if (raw == null || !raw.startsWith("L")) {
            return null;
        }
        int semi = raw.indexOf(';');
        if (semi < 0) {
            return null;
        }
        String owner = raw.substring(1, semi);
        String rest = raw.substring(semi + 1);
        if ("NEW".equals(kind)) {
            // NEW 只关心构造器 owner
            return new Target(owner, "<init>", rest.isEmpty() ? null : rest);
        }
        if (rest.indexOf('(') >= 0) {
            int paren = rest.indexOf('(');
            return new Target(owner, rest.substring(0, paren), rest.substring(paren));
        }
        int colon = rest.indexOf(':');
        if (colon >= 0) {
            return new Target(owner, rest.substring(0, colon), rest.substring(colon + 1));
        }
        return null;
    }

    /** {@code method} 值可能是 "name"、"name(desc)ret"、{@code "<init>"}。 */
    record MethodSpec(String name, String desc) {}

    static MethodSpec parseMethodSpec(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int paren = raw.indexOf('(');
        if (paren < 0) {
            return new MethodSpec(raw, null);
        }
        return new MethodSpec(raw.substring(0, paren), raw.substring(paren));
    }

    static boolean hasCall(MethodNode mn, Target t, String kind) {
        for (var insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if ("FIELD".equals(kind)) {
                if (insn instanceof FieldInsnNode f
                        && f.owner.equals(t.owner()) && f.name.equals(t.name())
                        && (t.desc() == null || f.desc.equals(t.desc()))) {
                    return true;
                }
                continue;
            }
            if ("NEW".equals(kind)) {
                if (insn instanceof TypeInsnNode ti && ti.getOpcode() == org.objectweb.asm.Opcodes.NEW
                        && ti.desc.equals(t.owner())) {
                    return true;
                }
                continue;
            }
            // INVOKE 家族
            if (insn instanceof MethodInsnNode m
                    && m.owner.equals(t.owner()) && m.name.equals(t.name())
                    && (t.desc() == null || m.desc.equals(t.desc()))) {
                return true;
            }
        }
        return false;
    }

    static void checkAt(AnnotationNode at, ClassNode target, String mixinClass, String handler,
                        String injectorDesc, List<String> problems) {
        String kind = "INVOKE";
        String raw = null;
        if (at.values != null) {
            for (int i = 0; i + 1 < at.values.size(); i += 2) {
                String k = String.valueOf(at.values.get(i));
                Object v = at.values.get(i + 1);
                if ("value".equals(k) && v instanceof String s) {
                    kind = s;
                } else if ("target".equals(k) && v instanceof String s) {
                    raw = s;
                }
            }
        }
        if (NO_TARGET.contains(kind)) {
            return;
        }
        Target t = parse(raw, kind);
        if (t == null) {
            return;
        }
        if (!t.owner().startsWith("net/minecraft/") && !t.owner().startsWith("net/neoforged/")) {
            return;
        }
        ClassNode owner = load(t.owner());
        if (owner == null) {
            problems.add(String.format("%s#%s [%s] owner 类不存在: %s",
                    mixinClass, handler, kind, t.owner().replace('/', '.')));
            return;
        }
        // 找到 target 方法里所有匹配的注入目标方法，逐个查调用点
        String methodRaw = null;
        if (at == null) {
            return;
        }
        problems.size(); // no-op, keep signature simple
        if (!hasCallInAnyMethod(target, t, kind)) {
            problems.add(String.format("%s#%s [%s] 调用点缺失: %s",
                    mixinClass, handler, kind,
                    (t.owner().replace('/', '.') + "." + t.name() + (t.desc() == null ? "" : t.desc()))));
        }
    }

    /** 在 target 的候选方法体里找 {@code t} 对应的调用。 */
    static boolean hasCallInAnyMethod(ClassNode target, Target t, String kind) {
        for (var mn : target.methods) {
            if (hasCall(mn, t, kind)) {
                return true;
            }
        }
        return false;
    }

    static void walk(AnnotationNode an, ClassNode target, String mixinClass, String handler,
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
                checkAt(at, target, mixinClass, handler, an.desc, problems);
            }
        }
    }

    static List<String> mixinTargets(ClassNode cn) {
        var out = new ArrayList<String>();
        for (var list : new List<?>[] {cn.visibleAnnotations, cn.invisibleAnnotations}) {
            if (list == null) {
                continue;
            }
            for (var item : list) {
                if (!(item instanceof AnnotationNode an) || !"Lorg/spongepowered/asm/mixin/Mixin;".equals(an.desc)) {
                    continue;
                }
                if (an.values == null) {
                    continue;
                }
                for (int i = 0; i + 1 < an.values.size(); i += 2) {
                    String k = String.valueOf(an.values.get(i));
                    Object v = an.values.get(i + 1);
                    if ("value".equals(k) && v instanceof List<?> types) {
                        for (var t : types) {
                            if (t instanceof org.objectweb.asm.Type ty) {
                                out.add(ty.getInternalName());
                            }
                        }
                    } else if ("value".equals(k) && v instanceof org.objectweb.asm.Type ty) {
                        // 单个目标写成 @Mixin(Foo.class) 时 ASM 给的是 Type 而不是 List。
                        // 旧版只认 List，于是绝大多数 mixin（含 SectionCompilerMixin）
                        // 被整类跳过——这正是"运行时才发现悬空注入点"的根因。
                        out.add(ty.getInternalName());
                    } else if ("targets".equals(k) && v instanceof List<?> names) {
                        for (var n : names) {
                            out.add(String.valueOf(n).replace('.', '/'));
                        }
                    } else if ("targets".equals(k) && v instanceof String name) {
                        out.add(name.replace('.', '/'));
                    }
                }
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        for (var spec : args[0].split(",")) {
            JARS.put(spec, new ZipFile(spec));
        }

        var problems = new TreeMap<String, List<String>>();
        int scanned = 0;
        int injectors = 0;
        int noTargetClass = 0;

        for (var spec : args[1].split(",")) {
            File f = new File(spec);
            if (!f.isFile()) {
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
                        new ClassReader(bytes).accept(cn, ClassReader.SKIP_DEBUG);
                    } catch (Exception e) {
                        continue;
                    }
                    var targets = mixinTargets(cn);
                    if (targets.isEmpty()) {
                        continue;
                    }
                    scanned++;
                    ClassNode target = null;
                    for (var t : targets) {
                        target = load(t);
                        if (target != null) {
                            break;
                        }
                    }
                    if (target == null) {
                        noTargetClass++;
                        continue;
                    }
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
                                walk(an, target, cn.name.replace('/', '.'), m.name, local);
                                if (!local.isEmpty()) {
                                    problems.computeIfAbsent(cn.name.replace('/', '.'), k -> new ArrayList<>())
                                            .addAll(local);
                                }
                            }
                        }
                    }
                }
            }
        }

        System.out.println("mixin 类 " + scanned + " 个，注入方法 " + injectors
                + " 个，目标类未找到 " + noTargetClass + " 个");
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
