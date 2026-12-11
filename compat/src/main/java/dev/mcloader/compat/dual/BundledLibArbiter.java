package dev.mcloader.compat.dual;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 自动仲裁 jar 内嵌（jarjar）库的版本冲突。
 *
 * <h2>要解决的问题</h2>
 * Fabric mod 可以把依赖打进自己的 jar（{@code fabric.mod.json} 的 {@code jars} 字段，
 * 实体在 {@code META-INF/jars/}）。纯 Fabric 环境下这没问题。
 * 但在双加载器环境里，同一个库常常存在两份：一份来自主环境（比如 Fabric API 大包），
 * 一份来自某个 mod 的内嵌。Fabric Loader 会把两份都放进类路径，
 * <b>旧的那份会抢先定义类</b>，于是主环境里的代码调用新版 API 就 {@code NoSuchMethodError}。
 *
 * <p>实测案例（ModMenu 21.0.3）：它内嵌 {@code fabric-api-base-2.0.6}，
 * 而主 Fabric API 是 {@code 2.1.1}。2.0.6 的 {@code EventFactory} 没有
 * {@code create(Class)}（只有 {@code createArrayBacked}/{@code createWithPhases}），
 * 于是主包的 {@code ServerPlayerEvents.<clinit>} 调 {@code create(Class)} 直接崩，
 * 整个 {@code fabric-data-attachment} 初始化器失败，客户端起不来。
 *
 * <h2>怎么仲裁</h2>
 * 对每个内嵌 jar：
 * <ul>
 *   <li>解析文件名得到 模块名 + 版本；</li>
 *   <li>在主环境里找同名模块：<b>主环境版本更高 → 剔除内嵌那份</b>，统一用主环境的；</li>
 *   <li>主环境没有这个模块 → 保留（比如 {@code placeholder-api} 不在 Fabric API 里）；</li>
 *   <li>内嵌版本不低 → 保留。</li>
 * </ul>
 *
 * <p>剔除方式是<b>改写 jar 后的副本</b>，不动用户原始文件：暂存目录里放的是改好的版本，
 * {@code mods/} 里那份保持原样（FML 侧也完全不受影响）。
 */
public final class BundledLibArbiter {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");

    /** {@code fabric-api-base-2.1.1+83db0abb5d.jar} → ("fabric-api-base", [2,1,1]) */
    private static final Pattern NAME_VERSION =
            Pattern.compile("^(?<name>.+?)-(?<ver>\\d+(?:\\.\\d+)*)(?:[+\\-].*)?\\.jar$");

    private BundledLibArbiter() {}

    /** 一把内嵌 jar 的仲裁结论。 */
    private record Decision(String path, String module, int[] version) {}

    /**
     * 主环境能提供的模块版本表：模块名 → 版本。
     *
     * @param hostJars 主环境里"提供库"的那些 jar（如 Fabric API 大包）。传目录也可以。
     */
    public static Map<String, int[]> hostVersions(List<Path> hostJars) {
        var out = new LinkedHashMap<String, int[]>();
        for (var jar : hostJars) {
            if (Files.isDirectory(jar)) {
                try (var s = Files.list(jar)) {
                    for (var child : (Iterable<Path>) s.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".jar")).sorted()::iterator) {
                        mergeHost(out, child);
                    }
                } catch (IOException e) {
                    LOGGER.warn("BundledLibArbiter: cannot list {}", jar, e);
                }
            } else {
                mergeHost(out, jar);
            }
        }
        return out;
    }

    private static void mergeHost(Map<String, int[]> out, Path jar) {
        // 自身文件名
        var nv = parseName(jar.getFileName().toString());
        if (nv != null) {
            putIfGreater(out, nv[0], parseVersion(nv[1]));
        }
        // 内嵌的（大包里每个子模块也算主环境提供）
        try (var z = new java.util.zip.ZipFile(jar.toFile())) {
            var meta = z.getEntry("fabric.mod.json");
            if (meta == null) {
                return;
            }
            var root = com.google.gson.JsonParser.parseString(
                    new String(z.getInputStream(meta).readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!root.has("jars")) {
                return;
            }
            for (var el : root.getAsJsonArray("jars")) {
                String p = el.isJsonPrimitive() ? el.getAsString()
                        : (el.getAsJsonObject().has("file") ? el.getAsJsonObject().get("file").getAsString() : null);
                if (p == null) {
                    continue;
                }
                var inner = parseName(p);
                if (inner != null) {
                    putIfGreater(out, inner[0], parseVersion(inner[1]));
                }
            }
        } catch (IOException | RuntimeException e) {
            // 读不了就当它不提供任何模块
        }
    }

    private static void putIfGreater(Map<String, int[]> out, String module, int[] ver) {
        var prev = out.get(module);
        if (prev == null || compare(ver, prev) > 0) {
            out.put(module, ver);
        }
    }

    /** 文件名 → [模块名, 版本字符串]，解析不出返回 null。 */
    private static String[] parseName(String fileName) {
        // 调用方可能传进来带路径的形式（fabric.mod.json 的 jars 字段常写
        // "META-INF/jars/fabric-api-base-2.1.1+xxx.jar"）。**必须先剥掉目录部分**，
        // 否则正则会把整段路径当成模块名，导致 host.get("fabric-api-base") 永远查不到，
        // 仲裁形同虚设（这个 bug 让第一次自动仲裁静默失效）。
        int slash = fileName.lastIndexOf('/');
        if (slash >= 0) {
            fileName = fileName.substring(slash + 1);
        }
        Matcher m = NAME_VERSION.matcher(fileName);
        if (!m.matches()) {
            return null;
        }
        return new String[] {m.group("name"), m.group("ver")};
    }

    private static int[] parseVersion(String v) {
        var parts = v.split("\\.");
        var out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }

    private static int compare(int[] a, int[] b) {
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    /**
     * 仲裁一个 jar。返回 {@code null} 表示无需改动（没有需要剔除的内嵌库）。
     * 否则返回<b>改写后的新 jar 字节</b>，调用方决定写到哪。
     *
     * @param jar       待处理 jar
     * @param host      主环境提供的模块版本表（{@link #hostVersions}）
     * @param logPrefix 日志前缀，便于定位是哪个 mod 触发的
     */
    public static byte[] arbitrate(Path jar, Map<String, int[]> host, String logPrefix) throws IOException {
        byte[] original = Files.readAllBytes(jar);
        com.google.gson.JsonObject root;
        try (var z = new java.util.zip.ZipFile(jar.toFile())) {
            var meta = z.getEntry("fabric.mod.json");
            if (meta == null) {
                return null;
            }
            root = com.google.gson.JsonParser.parseString(
                    new String(z.getInputStream(meta).readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException e) {
            return null;
        }
        if (!root.has("jars")) {
            return null;
        }

        var toDrop = new ArrayList<String>();
        var kept = new ArrayList<com.google.gson.JsonElement>();
        for (var el : root.getAsJsonArray("jars")) {
            String p = el.isJsonPrimitive() ? el.getAsString()
                    : (el.isJsonObject() && el.getAsJsonObject().has("file")
                            ? el.getAsJsonObject().get("file").getAsString() : null);
            if (p == null) {
                kept.add(el);
                continue;
            }
            var nv = parseName(p);
            if (nv == null) {
                kept.add(el);
                continue;
            }
            var hostVer = host.get(nv[0]);
            var selfVer = parseVersion(nv[1]);
            if (hostVer != null && compare(hostVer, selfVer) > 0) {
                toDrop.add(p);
                LOGGER.info("{} dropping bundled {} {} (host provides {})",
                        logPrefix, nv[0], nv[1], join(hostVer));
            } else {
                kept.add(el);
            }
        }

        if (toDrop.isEmpty()) {
            return null;
        }

        root.add("jars", toGsonArray(kept));
        var newMeta = root.toString().getBytes(StandardCharsets.UTF_8);

        // 重写 zip：跳过被剔除的内嵌条目，替换 fabric.mod.json
        var dropSet = new java.util.HashSet<>(toDrop);
        var buf = new ByteArrayOutputStream(original.length);
        try (var zin = new ZipInputStream(new ByteArrayInputStream(original));
                var zout = new JarOutputStream(buf)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (dropSet.contains(e.getName())) {
                    continue;
                }
                var out = new JarEntry(e.getName());
                out.setTime(e.getTime());
                zout.putNextEntry(out);
                if ("fabric.mod.json".equals(e.getName())) {
                    zout.write(newMeta);
                } else {
                    zin.transferTo(zout);
                }
                zout.closeEntry();
            }
        }
        return buf.toByteArray();
    }

    private static com.google.gson.JsonArray toGsonArray(List<com.google.gson.JsonElement> list) {
        var arr = new com.google.gson.JsonArray();
        for (var el : list) {
            arr.add(el);
        }
        return arr;
    }

    private static String join(int[] v) {
        var sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(v[i]);
        }
        return sb.toString();
    }

    /** 供日志统计用：扫描一个目录，返回会被仲裁的 jar 数（不改文件）。 */
    public static int countNeedingArbitration(Path modsDir, Map<String, int[]> host) {
        int n = 0;
        try (var s = Files.list(modsDir)) {
            for (var child : (Iterable<Path>) s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar")).sorted()::iterator) {
                try {
                    if (arbitrate(child, host, "[probe]") != null) {
                        n++;
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return n;
    }

    /** 未使用但保留：解出内嵌 jar 的清单（调试用）。 */
    static List<String> listBundled(Path jar) throws IOException {
        var out = new ArrayList<String>();
        try (var zin = new JarInputStream(Files.newInputStream(jar))) {
            JarEntry e;
            while ((e = zin.getNextJarEntry()) != null) {
                if (e.getName().startsWith("META-INF/jars/") && e.getName().endsWith(".jar")) {
                    out.add(e.getName());
                }
            }
        }
        return out;
    }
}
