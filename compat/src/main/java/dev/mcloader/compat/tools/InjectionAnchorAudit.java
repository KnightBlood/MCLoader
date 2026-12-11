package dev.mcloader.compat.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * 静态审计：每个 Fabric mixin handler 的 {@code @At} 锚点，在<b>打过 NeoForge 补丁的字节码</b>里
 * 是否还真实存在。
 *
 * <h2>为什么需要它</h2>
 * Mixin 遇到第一个注入失败就抛 {@code MixinApplyError}，整个启动挂掉。想弄清"到底有多少注入点
 * 因为 NeoForge 的 patch 而悬空"，靠反复启动去试是 O(n) 次完整启动，代价极高。
 * 而这件事本质上是静态可判定的：锚点就是一条 invoke / field / new 指令，
 * 只要在目标方法的字节码里找不到它，注入必然失败。
 *
 * <p>本工具把"能不能注入"从运行期问题变成编译期问题，一次扫描给出完整清单。
 *
 * <h2>判定范围</h2>
 * 只审计有明确字节码锚点的注入：
 * <ul>
 *   <li>{@code INVOKE} —— 目标方法里是否存在对 {@code owner.name(desc)} 的调用</li>
 *   <li>{@code FIELD} —— 是否存在对 {@code owner.name:desc} 的读写</li>
 *   <li>{@code NEW} —— 是否存在 {@code new owner} 且调用 {@code owner.<init>(desc)}</li>
 * </ul>
 * {@code HEAD}/{@code RETURN}/{@code TAIL} 一定成立，不审计；
 * {@code MIXINEXTRAS:EXPRESSION}、{@code CONSTANT}、{@code STORE}/{@code LOAD} 需要完整
 * 表达式引擎才能判定，单独归到 {@code UNVERIFIABLE} 里列出来，不假装通过。
 *
 * <h2>已知局限</h2>
 * 不做 {@code slice} / {@code ordinal} 校验：锚点存在但被 slice 排除的情况这里看不出来。
 * 因此本工具是"必要条件的过滤器"——它报 OK 不代表一定能注入，但它报 MISSING 就一定注不进。
 * 反过来用最省事：只处理它报 MISSING 的部分，剩下的交给一次真实启动去确认。
 */
public final class InjectionAnchorAudit {

    /** 需要逐条核对字节码锚点的 {@code @At} 类型。 */
    private static final Set<String> ANCHORED = Set.of("INVOKE", "FIELD", "NEW");

    private InjectionAnchorAudit() {}

    public static void main(String[] args) throws IOException {
        Path jar = null;
        Path graph = null;
        Path out = null;
        Path modsDir = null;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--jar" -> jar = Path.of(args[i + 1]);
                case "--graph" -> graph = Path.of(args[i + 1]);
                case "--out" -> out = Path.of(args[i + 1]);
                case "--mods-dir" -> modsDir = Path.of(args[i + 1]);
                default -> {
                    System.err.println("unknown option " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (jar == null || graph == null) {
            System.err.println("usage: InjectionAnchorAudit --jar <patched.jar> --graph <mixin-graph.json>"
                    + " [--mods-dir <dir>] [--out report.txt]");
            System.exit(2);
        }

        var classes = indexJar(jar);
        System.out.println("indexed " + classes.size() + " class(es) from " + jar.getFileName());

        // 只审计 Fabric mod 的 mixin。NeoForge mod（AE2 / GuideME / 测试 mod）自己就运行在
        // NeoForge 的 mixin 体系里，它们本来就能工作；混进来只会制造假缺口。
        //
        // 用"排除法"而不是"白名单"：fabric-api 是一个 bundle，真正的 mixin 在它内部
        // 展开出来的 46 个模块 jar 里（名字形如 fabric-content-registries-v0-*.jar），
        // 这些文件不在 mods 目录下。所以判定"不是 NeoForge mod"比判定"是 Fabric mod"稳。
        Set<String> neoForgeJars = modsDir == null ? null : neoForgeModJars(modsDir);
        if (neoForgeJars != null) {
            System.out.println("excluded (non-fabric) mod jars: " + neoForgeJars);
        }

        var root = JsonParser.parseString(Files.readString(graph, StandardCharsets.UTF_8)).getAsJsonObject();
        var mixins = root.getAsJsonObject("mixins");

        var missing = new TreeMap<String, List<String>>();
        var methodAbsent = new TreeMap<String, List<String>>();
        var outOfJar = new TreeMap<String, List<String>>();
        var unverifiable = new TreeMap<String, List<String>>();
        int checked = 0;
        int ok = 0;

        for (var entry : mixins.entrySet()) {
            String mixinName = entry.getKey();
            var record = entry.getValue().getAsJsonObject();
            if (neoForgeJars != null && neoForgeJars.contains(str(record, "jar"))) {
                continue;
            }
            var targetClasses = strings(record.getAsJsonArray("targets"));
            if (targetClasses.isEmpty()) {
                continue;
            }
            var handlers = record.getAsJsonArray("handlers");
            if (handlers == null) {
                continue;
            }
            for (var handlerElement : handlers) {
                var handler = handlerElement.getAsJsonObject();
                String kind = str(handler, "kind");
                String at = str(handler, "at");
                String atTarget = str(handler, "atTarget");
                var methods = strings(handler.getAsJsonArray("targets"));

                if (at == null) {
                    continue;
                }
                if (!ANCHORED.contains(at)) {
                    if ("MIXINEXTRAS:EXPRESSION".equals(at) || "CONSTANT".equals(at)) {
                        unverifiable.computeIfAbsent(mixinName, k -> new ArrayList<>())
                                .add(handler.get("handler").getAsString() + " [" + at + "]");
                    }
                    continue;
                }
                if (atTarget == null || atTarget.isBlank()) {
                    continue;
                }

                checked++;
                boolean found = false;
                boolean classPresent = false;
                boolean methodPresent = false;
                var scannedMethods = new TreeSet<String>();
                for (String dotted : targetClasses) {
                    var info = classes.get(dotted.replace('.', '/'));
                    if (info == null) {
                        continue;
                    }
                    classPresent = true;
                    for (var methodEntry : info.methods.entrySet()) {
                        String methodName = methodEntry.getKey();
                        // handler.targets 为空表示"目标类里所有同名方法"，这里退化为全扫
                        if (!methods.isEmpty() && !methods.contains(methodName)) {
                            continue;
                        }
                        methodPresent = true;
                        scannedMethods.add(dotted + "#" + methodName);
                        if (matchesAnchor(at, atTarget, methodEntry.getValue())) {
                            found = true;
                            break;
                        }
                    }
                    if (found) {
                        break;
                    }
                }

                String where = handler.get("handler").getAsString()
                        + " [" + at + " " + atTarget + "]"
                        + " in " + methods;
                if (found) {
                    ok++;
                } else if (!classPresent) {
                    // 目标类不在这份 jar 里：通常是客户端专用 mixin，跑服务端时根本不会加载，
                    // 不是"被 patch 掉了"，不能混进 MISSING 里制造噪音。
                    outOfJar.computeIfAbsent(mixinName, k -> new ArrayList<>())
                            .add(where + " (target class not in jar)");
                } else if (!methodPresent) {
                    methodAbsent.computeIfAbsent(mixinName, k -> new ArrayList<>())
                            .add(where + " (method not found)");
                } else {
                    // 顺便把"同一 owner 的其它锚点"列出来。绝大多数 NeoForge patch 是
                    // 把 A 调用换成 B 调用，把候选直接摆出来，判断就能一次做完，
                    // 不用再去 javap 一遍。
                    var alternatives = sameOwnerAlternatives(classes, targetClasses, methods, atTarget);
                    missing.computeIfAbsent(mixinName, k -> new ArrayList<>())
                            .add(where + " scanned=" + scannedMethods.size()
                                    + (alternatives.isEmpty() ? "" : "\n        candidates: " + alternatives));
                }
            }
        }

        var report = new StringBuilder();
        report.append("anchored handlers checked: ").append(checked)
                .append(", present: ").append(ok)
                .append(", missing: ").append(missing.values().stream().mapToInt(List::size).sum())
                .append(", methodAbsent: ").append(methodAbsent.values().stream().mapToInt(List::size).sum())
                .append(", outOfJar: ").append(outOfJar.values().stream().mapToInt(List::size).sum())
                .append('\n');

        report.append("\n=== MISSING (方法在，锚点不在 → 注入必然失败，必须改写) ===\n");
        appendGroup(report, missing);

        report.append("\n=== METHOD_ABSENT (目标方法本身没了 → 整个 handler 失去意义) ===\n");
        appendGroup(report, methodAbsent);

        report.append("\n=== OUT_OF_JAR (目标类不在这份 jar 里，通常是客户端专用，服务端不会加载) ===\n");
        appendGroup(report, outOfJar);

        report.append("\n=== UNVERIFIABLE (需要表达式引擎，交给真实启动确认) ===\n");
        appendGroup(report, unverifiable);

        System.out.print(report);
        if (out != null) {
            Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
            System.out.println("wrote " + out.toAbsolutePath());
        }
    }

    /**
     * 找出与原锚点"同一个 owner"的其它锚点，作为改写候选。
     *
     * <p>依据：NeoForge 的 patch 绝大多数是"把某个调用换成另一个调用"（同 owner 换方法名、
     * 或同方法名换 owner），所以同 owner 的候选通常就包含正确答案。
     * 只做提示，不做判断——是否等价必须人看语义。
     */
    private static String sameOwnerAlternatives(
            Map<String, ClassInfo> classes,
            List<String> targetClasses,
            List<String> methods,
            String atTarget) {
        String owner = anchorOwner(atTarget);
        var candidates = new TreeSet<String>();
        for (String dotted : targetClasses) {
            var info = classes.get(dotted.replace('.', '/'));
            if (info == null) {
                continue;
            }
            for (var entry : info.methods.entrySet()) {
                if (!methods.isEmpty() && !methods.contains(entry.getKey())) {
                    continue;
                }
                for (String anchor : entry.getValue()) {
                    String anchorOwner = anchorOwner(anchor);
                    if (owner != null && (anchorOwner == null || !anchorOwner.equals(owner))) {
                        continue;
                    }
                    candidates.add(anchor);
                }
            }
        }
        if (candidates.size() > 12) {
            var limited = new ArrayList<String>(candidates).subList(0, 12);
            return String.join("\n                    ", limited) + "\n                    ... (" + candidates.size() + " total)";
        }
        return String.join("\n                    ", candidates);
    }

    /**
     * 判断目标方法里是否存在该 {@code @At} 锚点。
     *
     * <p>{@code @At} 的 {@code target} 有四种写法，必须逐一对应，否则会误报：
     * <ul>
     *   <li>{@code Lowner;name(desc)} —— INVOKE / FIELD 的标准写法（FIELD 用 {@code :desc}）</li>
     *   <li>{@code (args)Lowner;} —— NEW 的描述符写法</li>
     *   <li>{@code pkg.Class} —— NEW 的类名写法</li>
     *   <li>{@code pkg.Class.name(desc)} —— 少数 mod 用的点号简写</li>
     * </ul>
     */
    private static boolean matchesAnchor(String at, String atTarget, Set<String> anchors) {
        if ("NEW".equals(at)) {
            if (atTarget.startsWith("(")) {
                return anchors.contains(atTarget);
            }
            return anchors.contains("NEW:" + atTarget.replace('.', '/'));
        }
        if (anchors.contains(atTarget)) {
            return true;
        }
        // 点号简写：pkg.Class.name(desc) -> Lpkg/Class;name(desc)
        int paren = atTarget.indexOf('(');
        if (paren > 0 && !atTarget.startsWith("L") && atTarget.indexOf('/') < 0) {
            String head = atTarget.substring(0, paren);
            int dot = head.lastIndexOf('.');
            if (dot > 0) {
                String converted = "L" + head.substring(0, dot).replace('.', '/') + ";"
                        + head.substring(dot + 1) + atTarget.substring(paren);
                return anchors.contains(converted);
            }
        }
        return false;
    }

    /** 从 {@code Lowner;name(desc)} / {@code (desc)Lowner;} / {@code NEW:owner} 里取出 owner。 */
    private static String anchorOwner(String anchor) {
        if (anchor == null) {
            return null;
        }
        if (anchor.startsWith("NEW:")) {
            return anchor.substring(4);
        }
        if (anchor.startsWith("(")) {
            // NEW 的 target 是描述符形态：(args)Lowner;
            int close = anchor.indexOf(')');
            if (close < 0 || close + 2 >= anchor.length()) {
                return null;
            }
            String ret = anchor.substring(close + 1);
            return ret.startsWith("L") ? ret.substring(1, ret.length() - 1) : null;
        }
        if (anchor.startsWith("L")) {
            int semi = anchor.indexOf(';');
            return semi < 0 ? null : anchor.substring(1, semi);
        }
        return null;
    }

    private static void appendGroup(StringBuilder report, Map<String, List<String>> group) {
        for (var e : group.entrySet()) {
            report.append(e.getKey()).append('\n');
            for (String line : e.getValue()) {
                report.append("    ").append(line).append('\n');
            }
        }
    }

    /** 扫 mods 目录，返回其中<b>没有</b> {@code fabric.mod.json} 的 jar 文件名集合（即 NeoForge mod）。 */
    private static Set<String> neoForgeModJars(Path modsDir) throws IOException {
        var out = new TreeSet<String>();
        if (!Files.isDirectory(modsDir)) {
            return out;
        }
        try (var stream = Files.list(modsDir)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                String name = path.getFileName().toString();
                if (!name.endsWith(".jar")) {
                    continue;
                }
                try (ZipFile zip = new ZipFile(path.toFile())) {
                    if (zip.getEntry("fabric.mod.json") == null) {
                        out.add(name);
                    }
                } catch (IOException ignored) {
                    // 坏 jar 由 ModDiscoverer 报，这里不重复报
                }
            }
        }
        return out;
    }

    /** 类名（内部名）-> 方法名 -> 该方法里出现过的所有锚点字符串。 */
    private static Map<String, ClassInfo> indexJar(Path jar) throws IOException {
        var out = new LinkedHashMap<String, ClassInfo>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                indexClass(bytes, out);
            }
        }
        return out;
    }

    private static void indexClass(byte[] bytes, Map<String, ClassInfo> out) {
        var info = new ClassInfo();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature,
                        String superName, String[] interfaces) {
                    info.name = name;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                        String signature, String[] exceptions) {
                    // 构造器在 @At NEW 里写作 <init>，方法名要保留原样
                    var anchors = info.methods.computeIfAbsent(name, k -> new TreeSet<>());
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String name2,
                                String descriptor2, boolean isInterface) {
                            anchors.add("L" + owner + ";" + name2 + descriptor2);
                            // @At(value="NEW", target=...) 用的是**描述符形态**：
                            //   (ctorArgs)Lowner;
                            // 而不是 "NEW:owner"。所以构造器调用要额外登记这一种写法，
                            // 否则所有 NEW 注入都会被误判成"锚点不存在"。
                            if ("<init>".equals(name2)) {
                                anchors.add(descriptor2 + "L" + owner + ";");
                            }
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name2,
                                String descriptor2) {
                            anchors.add("L" + owner + ";" + name2 + ":" + descriptor2);
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            if (opcode == Opcodes.NEW) {
                                anchors.add("NEW:" + type);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException e) {
            return;
        }
        if (info.name != null) {
            out.put(info.name, info);
        }
    }

    private static final class ClassInfo {
        String name;
        final Map<String, Set<String>> methods = new LinkedHashMap<>();
    }

    private static String str(JsonObject object, String key) {
        var element = object.get(key);
        return element == null || element.isJsonNull() ? null : element.getAsString();
    }

    private static List<String> strings(com.google.gson.JsonArray array) {
        var out = new ArrayList<String>();
        if (array != null) {
            array.forEach(e -> out.add(e.getAsString()));
        }
        return out;
    }
}
