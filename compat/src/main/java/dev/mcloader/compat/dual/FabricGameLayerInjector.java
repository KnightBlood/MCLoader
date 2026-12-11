package dev.mcloader.compat.dual;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 在 NeoForge 建立 {@code TransformingClassLoader} / game {@code ModuleLayer} 之前，
 * 把 Fabric mod jar 加进 {@code gameContent}。
 *
 * <p>这不是 mod 发现：Fabric Loader 仍然通过 {@link DualLoaderBootstrap} 自己扫描、解析、冻结并调用入口点。
 * 这里只解决一个类加载器可见性问题——如果 Fabric API 的类由 system classloader 加载，
 * 它就看不到由 NeoForge TCL 定义的 Minecraft 类，入口点阶段必然
 * {@code NoClassDefFoundError: net/minecraft/...}。
 *
 * <p>通过 ASM 在 {@code FMLLoader.create()} 调用
 * {@code buildTransformingLoader(..., gameContent)} 前插入
 * {@link #inject(List)}，因此不需要改 FML 源码。
 */
public final class FabricGameLayerInjector {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");
    private static final AtomicBoolean DONE = new AtomicBoolean();

    /** Fabric Loader 自己使用的 mods 目录属性；与 BridgeGameProvider 保持同一个来源。 */
    private static final String FABRIC_MODS = "fabric.modsFolder";
    private static final String FALLBACK_MODS = "mcloader.fabricModsDir";

    private FabricGameLayerInjector() {}

    /**
     * ASM 注入点。参数与返回值都故意只声明为 {@code List}，避免工具 jar 编译期依赖 FML 类型。
     */
    public static List<Object> inject(List<Object> gameContent) {
        if (!Boolean.getBoolean("mcloader.dual")
                || Boolean.getBoolean("mcloader.gameLayerInjectDisabled")
                || !DONE.compareAndSet(false, true)) {
            return gameContent;
        }

        var modsDir = modsDir();
        if (!Files.isDirectory(modsDir)) {
            LOGGER.info("game layer inject skipped: no mods dir {}", modsDir.toAbsolutePath());
            return gameContent;
        }

        var existing = existingModuleNames(gameContent);
        var paths = fabricJarPaths(modsDir);
        if (paths.isEmpty()) {
            LOGGER.info("game layer inject skipped: no Fabric jars in {}", modsDir.toAbsolutePath());
            return gameContent;
        }

        try {
            // Fabric API 的子模块会共享 net.fabricmc.fabric.api.util 等包。
            // 逐个注册成 automatic module 会触发 JPMS split-package 冲突，
            // 所以合并成一个 CompositeJarContents / 一个 automatic module。
            var module = newMergedJarContentsModule(paths);
            var name = moduleName(module);
            if (!existing.add(name)) {
                throw new IllegalStateException("Duplicate game layer module name " + name);
            }
            gameContent.add(module);
            LOGGER.info("game layer inject: module {} from {} (merged {} jar(s))",
                    name, modsDir.toAbsolutePath(), paths.size());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Failed to add Fabric jars to NeoForge game layer", e);
        }
        return gameContent;
    }

    private static Path modsDir() {
        var configured = System.getProperty(FABRIC_MODS);
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty(FALLBACK_MODS, "fabric-mods");
        }
        return Path.of(configured);
    }

    private static Set<String> existingModuleNames(List<Object> gameContent) {
        var out = new HashSet<String>();
        for (var element : gameContent) {
            try {
                out.add(moduleName(element));
            } catch (ReflectiveOperationException ignored) {
                // 不是 JarContentsModule 的元素不参与去重；FML 自己会在解析阶段报错。
            }
        }
        return out;
    }

    private static String moduleName(Object module) throws ReflectiveOperationException {
        return String.valueOf(module.getClass().getMethod("moduleName").invoke(module));
    }

    /**
     * 顶层 Fabric mod jar + 它声明的所有 jar-in-jar 都会成为 game layer 的独立模块。
     *
     * <p>只收含 {@code fabric.mod.json} 的 jar：真实部署里 {@code mods/} 往往同时放着
     * NeoForge mod（{@code META-INF/neoforge.mods.toml}），它们已由 FML 自己进 game layer，
     * 再塞一次会造成重复类定义。
     *
     * <p><b>原生版本优先。</b>同一个 mod 的 Fabric 版和 NeoForge 版同时躺在 {@code mods/} 时，
     * 若把 Fabric 版也塞进 game layer，两边会各自导出一套同名包，JPMS 直接报
     * {@code ResolutionException: Modules X and Y export package ... to module minecraft}
     * （实测由 {@code cp_lib} 触发：fabric 版与 neoforge 版都含
     * {@code com.litqa.croparium.util}）。所以这里用与
     * {@link dev.mcloader.compat.mixin.JarFabricModSource} 相同的规则跳过被原生版顶替的 jar，
     * 保证"发现层不桥接"和"类加载层不加模块"是同一个判断。
     *
     * <p>嵌套 jar 必须先落到临时文件，因为 FML 的 {@code JarContents.ofPath} 只接受文件系统路径。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean TEMP_CLEANED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final String TEMP_DIR_MARKER = "mcloader.tempDirName";

    private static List<Path> fabricJarPaths(Path modsDir) throws IllegalStateException {
        if (TEMP_CLEANED.compareAndSet(false, true)) {
            cleanupStaleTempDirs();
        }
        var nativeIds = dev.mcloader.compat.mixin.JarFabricModSource.scanNativeModIds(modsDir);
        var out = new LinkedHashSet<Path>();
        try (var stream = Files.list(modsDir)) {
            var jars = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .toList();
            for (var jar : jars) {
                var modId = fabricModId(jar);
                if (modId == null) {
                    LOGGER.debug("game layer inject: skip non-Fabric jar {} (no fabric.mod.json)",
                            jar.getFileName());
                    continue;
                }
                if (nativeIds.contains(modId)) {
                    LOGGER.info("game layer inject: skip Fabric build of '{}' ({}): a NeoForge build of"
                            + " the same modid is present, adding both would split packages", modId,
                            jar.getFileName());
                    continue;
                }
                // 先按"主环境高版本胜出"仲裁内嵌库，再解包。
                // 直接用原始 jar 会把 ModMenu 内嵌的 fabric-api-base-2.0.6 /
                // key-mapping-2.0.8 等旧库也塞进 game layer 模块，于是新版的
                // KeyMappingRegistryImpl 被旧版的盖掉，Fabric 的 MouseHandler mixin
                // 调 onScreenKey 直接 NoSuchMethodError（实测 dual160 崩在这）。
                // FabricModsStaging 里对暂存目录做过同样的仲裁，但那是给 Fabric Loader
                // 用的；本方法走的是原始 mods/ 目录，必须独立仲裁一次。
                Path jarForInjection = jar;
                try {
                    var fixed = BundledLibArbiter.arbitrate(
                            jar, BundledLibArbiter.hostVersions(jars), "game layer/" + jar.getFileName());
                    if (fixed != null) {
                        var tmp = Files.createTempFile("mcloader-arb-", "-" + jar.getFileName());
                        tmp.toFile().deleteOnExit();
                        Files.write(tmp, fixed);
                        jarForInjection = tmp;
                    }
                } catch (IOException | RuntimeException e) {
                    LOGGER.warn("game layer inject: bundled lib arbitration failed for {} (using original)",
                            jar.getFileName(), e);
                }
                out.add(jarForInjection);
                out.addAll(extractNestedJars(jarForInjection));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan Fabric mods directory " + modsDir, e);
        }
        return List.copyOf(out);
    }

    /**
     * {@code fabric.mod.json} 是 Fabric mod 的唯一权威标记；NeoForge mod 没有它。
     *
     * @return jar 的 Fabric mod id；不是 Fabric mod 时返回 {@code null}
     */
    private static String fabricModId(Path jarPath) {
        try (var jar = new JarFile(jarPath.toFile())) {
            var entry = jar.getJarEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }
            var root = JsonParser.parseString(
                            new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return root.has("id") ? root.get("id").getAsString() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 启动时清理上一次运行遗留的嵌套 jar 临时目录。 */
    private static void cleanupStaleTempDirs() {
        try {
            var tmp = Path.of(System.getProperty("java.io.tmpdir"));
            if (!Files.isDirectory(tmp)) {
                return;
            }
            var self = System.getProperty(TEMP_DIR_MARKER, "");
            int removed = 0;
            try (var stream = Files.list(tmp)) {
                for (var dir : (Iterable<Path>) stream
                        .filter(Files::isDirectory)
                        .filter(d -> {
                            var n = d.getFileName().toString();
                            return n.startsWith("mcloader-fabric-game-") && !n.equals(self);
                        })
                        .limit(500)::iterator) {
                    try {
                        try (var inner = Files.walk(dir)) {
                            inner.sorted(java.util.Comparator.reverseOrder())
                                    .forEach(f -> { try { Files.deleteIfExists(f); } catch (IOException ignored) {} });
                        }
                        removed++;
                    } catch (IOException ignored) {
                    }
                }
            }
            if (removed > 0) {
                LOGGER.info("game layer inject: cleaned {} stale nested-jar temp dir(s)", removed);
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("stale temp dir cleanup skipped: {}", e.toString());
        }
    }

    private static List<Path> extractNestedJars(Path topLevel) throws IllegalStateException {
        var out = new ArrayList<Path>();
        try (var jar = new JarFile(topLevel.toFile())) {
            var metadataEntry = jar.getJarEntry("fabric.mod.json");
            if (metadataEntry == null) {
                return out;
            }
            var metadata = new String(jar.getInputStream(metadataEntry).readAllBytes(), StandardCharsets.UTF_8);
            var root = JsonParser.parseString(metadata).getAsJsonObject();
            var jars = root.getAsJsonArray("jars");
            if (jars == null || jars.isEmpty()) {
                return out;
            }

            Path tempDir = null;
            var index = 0;
            for (var element : jars) {
                var name = element.isJsonPrimitive()
                        ? element.getAsString()
                        : element.getAsJsonObject().get("file").getAsString();
                var entry = jar.getJarEntry(name);
                if (entry == null && !name.startsWith("META-INF/")) {
                    entry = jar.getJarEntry("META-INF/jars/" + name);
                }
                if (entry == null) {
                    LOGGER.warn("game layer inject: missing nested jar {} in {}", name, topLevel.getFileName());
                    continue;
                }
                if (tempDir == null) {
                    tempDir = Files.createTempDirectory("mcloader-fabric-game-");
                    System.setProperty(TEMP_DIR_MARKER, tempDir.getFileName().toString());
                    tempDir.toFile().deleteOnExit();
                }
                var fileName = Path.of(name).getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
                var target = tempDir.resolve((index++) + "-" + fileName);
                Files.write(target, jar.getInputStream(entry).readAllBytes());
                target.toFile().deleteOnExit();
                out.add(target);
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Failed to read nested jars from " + topLevel, e);
        }
        return out;
    }

    private static Object newMergedJarContentsModule(Collection<Path> paths) throws ReflectiveOperationException {
        var loader = FabricGameLayerInjector.class.getClassLoader();
        var jarContents = Class.forName("net.neoforged.fml.jarcontents.JarContents", false, loader);
        var ofPaths = jarContents.getDeclaredMethod("ofPaths", Collection.class);
        ofPaths.setAccessible(true);
        var contents = ofPaths.invoke(null, paths);

        var moduleType = Class.forName("net.neoforged.fml.classloading.JarContentsModule", false, loader);
        Constructor<?> constructor = moduleType.getConstructor(jarContents);
        return constructor.newInstance(contents);
    }
}
