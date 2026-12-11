package dev.mcloader.compat.mixin;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 从真实 mods 目录读取 Fabric mod，包括 fabric-api 这类 jar-in-jar 结构。
 *
 * <p>{@code -Dmcloader.fabricModsJar.dir=<dir>} 指定目录。每个顶层 jar 的
 * {@code fabric.mod.json} 里的 {@code "jars"} 数组会递归展开，每个嵌套 jar 也当作独立 mod。
 *
 * <p><b>原生 NeoForge 版本优先。</b>同一个目录里经常同时躺着某个 mod 的 Fabric 版和
 * NeoForge 版（下载时两个都拖进来了）。这两份会被两套加载器各自加载一次：FML 按
 * {@code neoforge.mods.toml} 装 NeoForge 版，本类按 {@code fabric.mod.json} 装 Fabric 版，
 * 结果是同一个 modid 在注册表里注册两遍（block / item / block entity 同名冲突），而且
 * 两份 jar 往往带同名 mixin 配置（例如 {@code avaritia.mixins.json}），Mixin 直接报重复。
 *
 * <p>所以发现阶段先扫一遍目录里所有 jar 的 {@code META-INF/neoforge.mods.toml} /
 * {@code META-INF/mods.toml}，拿到"原生可加载的 modid"集合；随后凡是 modid 落在该集合里的
 * Fabric jar 一律跳过，并在日志里点名说明被谁顶替。桥接层只负责<b>没有</b> NeoForge 版的 mod。
 */
public final class JarFabricModSource implements FabricModSource {

    public static final String PROPERTY = "mcloader.fabricModsJar.dir";

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    /** NeoForge 26.x 的 mod 元数据路径。 */
    public static final String NEOFORGE_TOML = "META-INF/neoforge.mods.toml";
    /** 旧版 Forge / 部分 NeoForge 包用的路径。 */
    public static final String LEGACY_TOML = "META-INF/mods.toml";
    /** NeoForge 的 jar-in-jar 描述文件；{@code -standalone} 包装器靠它把内层 mod 交给 FML。 */
    public static final String JARJAR_METADATA = "META-INF/jarjar/metadata.json";

    /** jarjar 递归深度上限，防止构造出来的包把启动拖死。 */
    private static final int MAX_JARJAR_NESTING = 4;

    private static final Pattern MOD_ID = Pattern.compile("modId\\s*=\\s*\"([^\"]+)\"");

    @Override
    public List<FabricMod> discover() {
        var configured = System.getProperty(PROPERTY);
        if (configured == null || configured.isBlank()) {
            return List.of();
        }
        var dir = Path.of(configured);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }

        var nativeIds = scanNativeModIds(dir);
        var skipped = new ArrayList<String>();
        var out = new ArrayList<FabricMod>();
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .forEach(jar -> readTopLevel(jar, out, nativeIds, skipped));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan " + PROPERTY, e);
        }
        if (!skipped.isEmpty()) {
            LOGGER.info("Fabric build(s) superseded by native NeoForge builds, not bridged: {}", skipped);
        }
        return out;
    }

    /**
     * 扫描目录里所有 jar 声明的原生（NeoForge / Forge）modid。
     *
     * <p>只认 {@code [[mods]]} 段里的 {@code modId}：{@code [[dependencies.x]]} 段里也有
     * {@code modId}，那是"依赖谁"而不是"我是谁"，混进来会把被依赖的 mod 误判成原生，
     * 从而把真正需要桥接的 Fabric 版也跳掉。
     */
    public static Set<String> scanNativeModIds(Path dir) {
        var ids = new LinkedHashSet<String>();
        try (var stream = Files.list(dir)) {
            for (var jar : (Iterable<Path>) stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()::iterator) {
                ids.addAll(nativeModIds(jar));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan native mod ids in " + dir, e);
        }
        return ids;
    }

    /**
     * 单个 jar 声明的原生 modid（无 mods.toml 时返回空集）。
     *
     * <p>会递归进 jarjar 内层。有些 mod 的下载包是个「包装器」：顶层只有
     * {@code META-INF/jarjar/metadata.json}，真正的 {@code neoforge.mods.toml} 在被它指着的内层 jar 里
     * （文件名通常带 {@code -standalone}）。FML 的 {@code JarInJarDependencyLocator} 会把内层解出来
     * 当独立 ModFile 加载，所以这个 modid 属于「原生可加载」。只看顶层的话会把它判成"没有原生版"，
     * 于是同一 modid 的 Fabric 版也被桥接一遍 → 注册两次。
     */
    public static Set<String> nativeModIds(Path jarPath) {
        var ids = new LinkedHashSet<String>();
        try (var jar = new JarFile(jarPath.toFile())) {
            collectFromJarFile(jar, ids, 0);
        } catch (IOException e) {
            LOGGER.warn("Could not read mod metadata of {}: {}", jarPath.getFileName(), e.toString());
        }
        return ids;
    }

    private static void collectFromJarFile(JarFile jar, Set<String> ids, int depth) throws IOException {
        for (var name : new String[] {NEOFORGE_TOML, LEGACY_TOML}) {
            var entry = jar.getJarEntry(name);
            if (entry == null) {
                continue;
            }
            try (InputStream in = jar.getInputStream(entry)) {
                ids.addAll(parseModIds(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            }
        }
        if (depth >= MAX_JARJAR_NESTING) {
            return;
        }
        var metadata = jar.getJarEntry(JARJAR_METADATA);
        if (metadata == null) {
            return;
        }
        String json;
        try (InputStream in = jar.getInputStream(metadata)) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (var nested : jarjarPaths(json)) {
            var entry = jar.getJarEntry(nested);
            if (entry == null) {
                // metadata.json 声明了但包里没有：FML 自己也会在解包时炸，这里只提示不插手。
                LOGGER.warn("{} declares jarjar {} but does not contain it", jar.getName(), nested);
                continue;
            }
            try (InputStream in = jar.getInputStream(entry)) {
                collectFromBytes(in.readAllBytes(), ids, depth + 1);
            }
        }
    }

    private static void collectFromBytes(byte[] archive, Set<String> ids, int depth) {
        var files = new HashMap<String, byte[]>();
        try (var zip = new ZipInputStream(new java.io.ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    files.put(entry.getName(), zip.readAllBytes());
                }
            }
        } catch (IOException e) {
            LOGGER.warn("Could not read nested jarjar archive: {}", e.toString());
            return;
        }
        for (var name : new String[] {NEOFORGE_TOML, LEGACY_TOML}) {
            var data = files.get(name);
            if (data != null) {
                ids.addAll(parseModIds(new String(data, StandardCharsets.UTF_8)));
            }
        }
        if (depth >= MAX_JARJAR_NESTING) {
            return;
        }
        var metadata = files.get(JARJAR_METADATA);
        if (metadata == null) {
            return;
        }
        for (var nested : jarjarPaths(new String(metadata, StandardCharsets.UTF_8))) {
            var data = files.get(nested);
            if (data != null) {
                collectFromBytes(data, ids, depth + 1);
            }
        }
    }

    private static List<String> jarjarPaths(String json) {
        var paths = new ArrayList<String>();
        try {
            var jars = JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("jars");
            if (jars == null) {
                return paths;
            }
            for (var element : jars) {
                var path = element.getAsJsonObject().get("path");
                if (path != null && path.isJsonPrimitive()) {
                    paths.add(path.getAsString());
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Could not parse {}: {}", JARJAR_METADATA, e.toString());
        }
        return paths;
    }

    /**
     * 从 mods.toml 文本里取出 {@code [[mods]]} 段的 modId。
     *
     * <p>按 {@code [[} 切段而不是逐行扫，避免把 {@code [[dependencies.xxx]]} 段里的
     * {@code modId} 也算进来；{@code modId="x" #mandatory} 这类行尾注释不影响匹配。
     */
    public static Set<String> parseModIds(String toml) {
        var ids = new LinkedHashSet<String>();
        for (var section : toml.split("\\[\\[")) {
            if (!section.startsWith("mods]]")) {
                continue;
            }
            var matcher = MOD_ID.matcher(section);
            if (matcher.find()) {
                ids.add(matcher.group(1));
            }
        }
        return ids;
    }

    private static void readTopLevel(
            Path path, List<FabricMod> out, Set<String> nativeIds, List<String> skipped) {
        try (var jar = new JarFile(path.toFile())) {
            var metadata = jar.getJarEntry("fabric.mod.json");
            if (metadata == null) {
                return;
            }
            var root = JsonParser.parseString(
                            new String(jar.getInputStream(metadata).readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            var modId = root.has("id") ? root.get("id").getAsString() : null;
            if (modId != null && nativeIds.contains(modId)) {
                LOGGER.info(
                        "Skipping Fabric build of '{}' ({}): the same directory contains a NeoForge build of"
                                + " that modid, which FML loads natively. Bridging both would register the mod twice.",
                        modId, path.getFileName());
                skipped.add(modId);
                return;
            }
            out.add(readJar(jar));

            var jars = root.getAsJsonArray("jars");
            if (jars == null) {
                return;
            }
            for (var element : jars) {
                var nestedPath = element.isJsonPrimitive()
                        ? element.getAsString()
                        : element.getAsJsonObject().get("file").getAsString();
                var entry = jar.getJarEntry(nestedPath);
                if (entry == null) {
                    continue;
                }
                try (var nested = new ZipInputStream(jar.getInputStream(entry))) {
                    var mod = readNested(nested);
                    if (mod == null) {
                        continue;
                    }
                    if (nativeIds.contains(mod.id())) {
                        LOGGER.info(
                                "Skipping nested Fabric build of '{}' ({} in {}): superseded by a native"
                                        + " NeoForge build of the same modid.",
                                mod.id(), nestedPath, path.getFileName());
                        skipped.add(mod.id());
                        continue;
                    }
                    out.add(mod);
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Failed to read Fabric mod " + path, e);
        }
    }

    private static FabricMod readJar(JarFile jar) throws IOException {
        var files = new HashMap<String, byte[]>();
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (!entry.isDirectory()) {
                files.put(entry.getName(), jar.getInputStream(entry).readAllBytes());
            }
        }
        var metadata = new String(files.get("fabric.mod.json"), StandardCharsets.UTF_8);
        return new FabricMod(FabricModParser.parse("jar", metadata).modId(), files);
    }

    private static FabricMod readNested(ZipInputStream zip) throws IOException {
        var files = new HashMap<String, byte[]>();
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            if (!entry.isDirectory()) {
                files.put(entry.getName(), zip.readAllBytes());
            }
        }
        var metadata = files.get("fabric.mod.json");
        if (metadata == null) {
            return new FabricMod("unknown", Map.of());
        }
        return new FabricMod(
                FabricModParser.parse("nested", new String(metadata, StandardCharsets.UTF_8)).modId(),
                files);
    }
}
