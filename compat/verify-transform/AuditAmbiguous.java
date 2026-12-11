import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 专项审计：<b>重载歧义</b>导致的 {@code Scanned 0 target(s)}。
 *
 * <h2>为什么需要单独一个工具</h2>
 * {@link AuditInjections2} 判的是"目标方法体里到底有没有那个调用"，它用
 * {@code hasCallInAnyMethod} 扫<b>所有</b>同名方法，所以<b>恰好漏掉</b>这一类：
 * <pre>
 *   @Inject(method = "compile", at = @At(INVOKE ... betweenClosed ...))
 * </pre>
 * 目标类里有两个 {@code compile}，Mixin 按名匹配只命中其中一个（4 参纯委托版本），
 * 锚点却在另一个（5 参）里 —— 于是运行时 {@code (0/1) succeeded, Scanned 0 target(s)}。
 * 这正是 fabric-renderer-api-v1 的 SectionCompilerMixin 在 NeoForge 26.3 上炸掉的原因。
 *
 * <h2>判据</h2>
 * 对每个带注入注解的方法：
 * <ol>
 *   <li>取注解的 {@code method} 值；若它<b>已经带描述符</b>（含 {@code (}），跳过 —— 作者已消歧；</li>
 *   <li>在目标类里数该名字的方法个数；只有一个则跳过 —— 不存在歧义；</li>
 *   <li>有多个时，逐个方法体检查 {@code @At.target} 是否命中：
 *       如果只有<b>部分</b>重载含锚点，就是真歧义（Mixin 选哪个不受控）；
 *       如果<b>全部</b>重载都含锚点，则无所谓（选谁都对）。</li>
 * </ol>
 *
 * <p>用法：{@code java AuditAmbiguous <patched-jars 逗号分隔> <mixin-jars 逗号分隔>}
 */
public final class AuditAmbiguous {
    private static final java.util.Map<String, ZipFile> JARS = new java.util.TreeMap<>();

    private static final Set<String> INJECTORS = new LinkedHashSet<>(List.of(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapwithcondition/WrapWithCondition;"));

    public static void main(String[] args) throws Exception {
        for (var spec : args[0].split(",")) {
            JARS.put(spec, new ZipFile(spec));
        }

        var problems = new TreeMap<String, List<String>>();
        int mixins = 0;
        int ambiguous = 0;

        for (var spec : args[1].split(",")) {
            File f = new File(spec);
            if (!f.isFile()) continue;
            try (var jar = new ZipFile(f)) {
                Enumeration<? extends ZipEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (!entry.getName().endsWith(".class") || entry.getName().contains("$")) continue;
                    byte[] bytes;
                    try (var in = jar.getInputStream(entry)) { bytes = in.readAllBytes(); }
                    var cn = new ClassNode();
                    try {
                        new ClassReader(bytes).accept(cn, ClassReader.SKIP_DEBUG);
                    } catch (Exception e) {
                        continue;
                    }
                    var targets = mixinTargets(cn);
                    if (targets.isEmpty()) continue;
                    mixins++;

                    for (var t : targets) {
                        ClassNode target = load(t);
                        if (target == null) continue;
                        for (var m : cn.methods) {
                            for (var list : new List<?>[] {m.visibleAnnotations, m.invisibleAnnotations}) {
                                if (list == null) continue;
                                for (var item : list) {
                                    if (!(item instanceof AnnotationNode an) || !INJECTORS.contains(an.desc)) continue;
                                    String methodAttr = methodAttr(an);
                                    if (methodAttr == null) continue;
                                    if (methodAttr.contains("(")) continue;   // 作者已写描述符
                                    String name = methodAttr;
                                    // 目标类里同名方法
                                    var overloads = new ArrayList<MethodNode>();
                                    for (var tm : target.methods) {
                                        if (tm.name.equals(name)) overloads.add(tm);
                                    }
                                    if (overloads.size() < 2) continue;
                                    // 逐个重载看锚点命中
                                    var at = atTarget(an);
                                    if (at == null) continue;   // HEAD/TAIL/RETURN 之类无 target
                                    int hit = 0;
                                    for (var om : overloads) {
                                        if (containsCall(om, at)) hit++;
                                    }
                                    if (hit == 0 || hit == overloads.size()) continue;
                                    ambiguous++;
                                    problems.computeIfAbsent(cn.name.replace('/', '.'), k -> new ArrayList<>())
                                            .add(String.format("%s [%s] 目标 %s 有 %d 个同名重载，只有 %d 个含锚点 %s",
                                                    m.name, shortDesc(an.desc), name,
                                                    overloads.size(), hit, at));
                                }
                            }
                        }
                    }
                }
            }
        }

        System.out.println("mixin 类 " + mixins + " 个，重载歧义 " + ambiguous + " 处");
        if (problems.isEmpty()) {
            System.out.println("(无)");
        }
        for (var e : problems.entrySet()) {
            System.out.println("\n=== " + e.getKey());
            for (var line : e.getValue()) {
                System.out.println("  " + line);
            }
        }
        System.out.println("\n重载歧义合计: " + ambiguous);
    }

    private static String shortDesc(String desc) {
        if (desc.contains("Redirect")) return "Redirect";
        if (desc.contains("WrapOperation")) return "WrapOperation";
        if (desc.contains("Inject")) return "Inject";
        return desc;
    }

    private static String methodAttr(AnnotationNode an) {
        if (an.values == null) return null;
        for (int i = 0; i + 1 < an.values.size(); i += 2) {
            if (!"method".equals(an.values.get(i))) continue;
            Object v = an.values.get(i + 1);
            if (v instanceof List<?> list && !list.isEmpty()) return String.valueOf(list.get(0));
            if (v instanceof String s) return s;
        }
        return null;
    }

    /** 取 {@code at} 里第一个 @At 的 target。 */
    private static String atTarget(AnnotationNode an) {
        if (an.values == null) return null;
        for (int i = 0; i + 1 < an.values.size(); i += 2) {
            if (!"at".equals(an.values.get(i))) continue;
            Object v = an.values.get(i + 1);
            List<?> ats = v instanceof List<?> l ? l : List.of(v);
            for (var a : ats) {
                if (!(a instanceof AnnotationNode at) || at.values == null) continue;
                String value = null;
                String target = null;
                for (int j = 0; j + 1 < at.values.size(); j += 2) {
                    String k = String.valueOf(at.values.get(j));
                    if ("value".equals(k)) value = String.valueOf(at.values.get(j + 1));
                    if ("target".equals(k)) target = String.valueOf(at.values.get(j + 1));
                }
                // 只关心 INVOKE / FIELD / NEW 这类有具体目标的
                if (target != null && ("INVOKE".equals(value) || "FIELD".equals(value) || "NEW".equals(value)
                        || "INVOKE_ASSIGN".equals(value))) {
                    return target;
                }
            }
        }
        return null;
    }

    private static boolean containsCall(MethodNode mn, String target) {
        if (mn.instructions == null) return false;
        // @At.target 有两种写法：
        //   Lowner;name(desc)ret   —— 描述符风格
        //   owner.name(desc)ret    —— 类点名风格（无 L/;，无返回类型）
        // 旧版只处理第一种，于是 ModelBlockRenderer.tesselateBlock(...) 这种
        // 被当成"两边都不命中"，hit==0 直接跳过 —— 漏掉了 tesselateBlockProxy。
        String needle = target;
        if (!needle.startsWith("L")) {
            int dot = needle.indexOf('.');
            int paren = needle.indexOf('(');
            if (dot > 0 && paren > dot) {
                needle = "L" + needle.substring(0, dot) + ";" + needle.substring(dot + 1);
            } else {
                needle = needle.replace('.', '/');
            }
        }
        for (var i = mn.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                if (needle.equals("L" + call.owner + ";" + call.name + call.desc)) return true;
                // owner.name(desc) 形式没有返回类型，前缀匹配即可
                if (!target.startsWith("L") && needle.startsWith("L" + call.owner + ";" + call.name + "(")
                        && call.desc.startsWith(needle.substring(needle.indexOf('(')))) return true;
            } else if (i instanceof org.objectweb.asm.tree.FieldInsnNode field) {
                if (needle.equals("L" + field.owner + ";" + field.name + ":" + field.desc)) return true;
            } else if (i instanceof org.objectweb.asm.tree.TypeInsnNode t) {
                if (target.startsWith("L") && target.endsWith(";")
                        && target.substring(1, target.length() - 1).equals(t.desc)) return true;
            }
        }
        return false;
    }

    private static ClassNode load(String internalName) {
        for (var z : JARS.values()) {
            var e = z.getEntry(internalName + ".class");
            if (e == null) continue;
            try (var in = z.getInputStream(e)) {
                var cn = new ClassNode();
                new ClassReader(in.readAllBytes()).accept(cn, ClassReader.SKIP_DEBUG);
                return cn;
            } catch (Exception ex) {
                return null;
            }
        }
        return null;
    }

    private static List<String> mixinTargets(ClassNode cn) {
        var out = new ArrayList<String>();
        for (var list : new List<?>[] {cn.visibleAnnotations, cn.invisibleAnnotations}) {
            if (list == null) continue;
            for (var item : list) {
                if (!(item instanceof AnnotationNode an)
                        || !"Lorg/spongepowered/asm/mixin/Mixin;".equals(an.desc)) continue;
                if (an.values == null) continue;
                for (int i = 0; i + 1 < an.values.size(); i += 2) {
                    String k = String.valueOf(an.values.get(i));
                    Object v = an.values.get(i + 1);
                    if ("value".equals(k) && v instanceof List<?> types) {
                        for (var t : types) {
                            if (t instanceof org.objectweb.asm.Type ty) out.add(ty.getInternalName());
                        }
                    } else if ("value".equals(k) && v instanceof org.objectweb.asm.Type ty) {
                        out.add(ty.getInternalName());
                    } else if ("targets".equals(k) && v instanceof List<?> names) {
                        for (var n : names) out.add(String.valueOf(n).replace('.', '/'));
                    } else if ("targets".equals(k) && v instanceof String name) {
                        out.add(name.replace('.', '/'));
                    }
                }
            }
        }
        return out;
    }
}
