package dev.mcloader.compat.dual;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 为 Fabric Loader 准备一个"只含需要桥接的 mod"的暂存目录。
 *
 * <p>为什么必须在文件系统层面做：Fabric Loader 的 mod 发现是<b>它自己</b>扫目录
 * （{@code fabric.modsFolder}，默认 {@code <gameDir>/mods}），完全不经过本工具的
 * {@link dev.mcloader.compat.mixin.JarFabricModSource}。所以只在发现层和 game layer 去重
 * 是不够的——Fabric 仍然会看到同名 Fabric jar，把它列进 mod 列表并实例化入口点，而它的类
 * 又因为 game layer 去重而根本没上 classpath，于是启动报
 * {@code IllegalStateException: Fabric entrypoints failed for Object: [avaritia: ..., cp_lib: ...]}。
 *
 * <p>做法：把真正要桥接的 jar 以硬链接（失败则退化为复制）汇集到一个独立目录，再把
 * {@code fabric.modsFolder} 指向它。硬链接不复制字节，几乎零成本；NeoForge 侧完全不受影响，
 * 因为 FML 仍然扫描原始 {@code mods/}。
 *
 * <p>目录里没有"被原生版顶替"的 jar 时直接返回原目录，不产生任何额外行为。
 */
public final class FabricModsStaging {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");

    /** 暂存目录名，位于 gameDir 下。 */
    public static final String STAGING_DIR_NAME = ".mcloader/fabric-mods";

    private FabricModsStaging() {}

    /**
     * @param modsDir 真实 mods 目录
     * @return 供 Fabric Loader 使用的目录：无需过滤时就是 {@code modsDir} 本身
     */
    public static Path prepare(Path modsDir) {
        if (!Files.isDirectory(modsDir)) {
            return modsDir;
        }
        var nativeIds = dev.mcloader.compat.mixin.JarFabricModSource.scanNativeModIds(modsDir);

        var absolute = modsDir.toAbsolutePath().normalize();
        var gameDir = absolute.getParent();
        if (gameDir == null) {
            LOGGER.warn("Fabric mods staging skipped: cannot derive game dir from {}", absolute);
            return modsDir;
        }
        // 注意：即使 nativeIds 为空也必须继续。
        // "有没有被原生版顶替"和"内嵌库版本要不要仲裁"是两件事。
        // ModMenu 就是典型：它没有 NeoForge 原生版（nativeIds 为空），
        // 但内嵌的 fabric-api-base-2.0.6 会盖掉主环境的 2.1.1。
        List<Path> keep = new ArrayList<>();
        List<Path> hidden = new ArrayList<>();
        try (var stream = Files.list(absolute)) {
            for (var jar : (Iterable<Path>) stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()::iterator) {
                var modId = fabricModId(jar);
                if (modId == null) {
                    continue; // NeoForge mod，Fabric 本来就不认
                }
                if (nativeIds.contains(modId)) {
                    hidden.add(jar.getFileName());
                } else {
                    keep.add(jar);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan " + absolute + " for Fabric staging", e);
        }

        if (hidden.isEmpty()) {
            // 没有"被原生版顶替"的 jar，但**仍可能需要仲裁内嵌库版本**。
            // 例如 ModMenu 没有 NeoForge 原生版（hidden 为空），可它内嵌的
            // fabric-api-base-2.0.6 会盖掉主环境的 2.1.1，导致 EventFactory 报
            // NoSuchMethodError。所以这里不能直接返回，要往下走一次仲裁。
            var host = BundledLibArbiter.hostVersions(hostJars(absolute));
            if (!anyNeedsArbitration(keep, host)) {
                return modsDir;
            }
            return buildStaging(gameDir, keep, hidden, host);
        }
        return buildStaging(gameDir, keep, hidden, BundledLibArbiter.hostVersions(hostJars(absolute)));
    }

    /** 有任何一个 jar 的内嵌库需要按版本剔除，就返回 true。 */
    private static boolean anyNeedsArbitration(List<Path> jars, Map<String, int[]> host) {
        for (var jar : jars) {
            try {
                if (BundledLibArbiter.arbitrate(jar, host, "[probe]") != null) {
                    return true;
                }
            } catch (IOException | RuntimeException ignored) {
                // 读不了就当它不需要处理
            }
        }
        return false;
    }

    private static Path buildStaging(Path gameDir, List<Path> keep, List<Path> hidden, Map<String, int[]> host) {
        var staging = gameDir.resolve(STAGING_DIR_NAME);
        try {
            reset(staging);
            int arbitrated = 0;
            for (var jar : keep) {
                var target = staging.resolve(jar.getFileName().toString());
                // 先尝试仲裁内嵌库版本；不需要改动就退回硬链接（零拷贝）
                byte[] fixed = null;
                try {
                    fixed = BundledLibArbiter.arbitrate(jar, host, "mods/" + jar.getFileName());
                } catch (IOException | RuntimeException e) {
                    LOGGER.warn("Bundled lib arbitration failed for {} (using original)", jar.getFileName(), e);
                }
                if (fixed != null) {
                    Files.write(target, fixed);
                    arbitrated++;
                } else {
                    link(jar, target);
                }
            }
            if (arbitrated > 0) {
                LOGGER.info("Bundled lib arbitration: {} jar(s) rewritten in staging to drop outdated"
                        + " bundled libraries (host versions win)", arbitrated);
            }
            LOGGER.info("Fabric mods staging: {} jar(s) exposed to Fabric Loader at {}, hidden (native NeoForge"
                    + " build present): {}", keep.size(), staging, hidden);
            return staging;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build Fabric mods staging dir " + staging, e);
        }
    }

    /**
     * 主环境里"提供库"的 jar：优先认 Fabric API 大包，其次全部 Fabric mod jar。
     *
     * <p>把这些交给 {@link BundledLibArbiter#hostVersions} 后，就能判断某个 mod 内嵌的
     * {@code fabric-api-base-2.0.6} 应该被主环境的 {@code 2.1.1} 顶替。
     */
    private static List<Path> hostJars(Path modsDir) {
        var out = new ArrayList<Path>();
        try (var stream = Files.list(modsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .forEach(out::add);
        } catch (IOException e) {
            LOGGER.warn("Cannot scan {} for host library jars", modsDir, e);
        }
        return out;
    }

    /** 清空我们自己的暂存目录。只删这个目录下的普通文件，不递归、不碰其他路径。 */
    private static void reset(Path staging) throws IOException {
        Files.createDirectories(staging);
        try (var stream = Files.list(staging)) {
            for (var child : (Iterable<Path>) stream.sorted(Comparator.naturalOrder())::iterator) {
                if (Files.isRegularFile(child)) {
                    Files.deleteIfExists(child);
                }
            }
        }
    }

    /** 优先硬链接（零拷贝）；跨卷或文件系统不支持时退化为复制。 */
    private static void link(Path source, Path target) throws IOException {
        try {
            Files.createLink(target, source);
        } catch (IOException | UnsupportedOperationException e) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String fabricModId(Path jarPath) {
        try (var jar = new JarFile(jarPath.toFile())) {
            var entry = jar.getJarEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }
            var root = com.google.gson.JsonParser.parseString(
                            new String(jar.getInputStream(entry).readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return root.has("id") ? root.get("id").getAsString() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
