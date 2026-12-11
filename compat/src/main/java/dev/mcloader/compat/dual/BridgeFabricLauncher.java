package dev.mcloader.compat.dual;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.launch.MappingConfiguration;

/**
 * 由 NeoForge 的 TransformingClassLoader 支撑的 FabricLauncher。
 *
 * <p>关键点：Fabric 不加载游戏类，所有类读取/加载都委托给 NeoForge TCL，
 * 因此游戏类只会被定义一次，只带一份 NeoForge 的 AT + Mixin 结果。
 * Fabric 侧只保留自己的 mod 发现与入口点调用。
 */
public final class BridgeFabricLauncher implements FabricLauncher {
    private final ClassLoader target;
    private final Path modsDir;
    private final MappingConfiguration mapping = new MappingConfiguration();
    private final List<Path> classPath = new ArrayList<>();

    public BridgeFabricLauncher(ClassLoader target, Path modsDir) {
        this.target = target;
        this.modsDir = modsDir;
        if (Files.isDirectory(modsDir)) {
            try (var stream = Files.list(modsDir)) {
                stream.filter(p -> p.getFileName().toString().endsWith(".jar"))
                        .sorted()
                        .forEach(classPath::add);
            } catch (IOException e) {
                throw new RuntimeException("Failed to list Fabric mods directory " + modsDir, e);
            }
        }
    }

    @Override
    public MappingConfiguration getMappingConfiguration() {
        return mapping;
    }

    @Override
    public void addToClassPath(Path path, String... allowedPrefixes) {
        classPath.add(path);
    }

    @Override
    public void setAllowedPrefixes(Path path, String... prefixes) {}

    @Override
    public void setValidParentClassPath(java.util.Collection<Path> paths) {}

    @Override
    public EnvType getEnvironmentType() {
        // 双加载器在 client Main（织入）时标记 "client"——client-only 的 fabric
        // 子 mod（screen/renderer/indigo 等）必须纳入 discovery，否则 client 端
        // reconcileModSets 会报 bridged/discovered 集合不一致
        return "client".equals(System.getProperty("mcloader.envSide", "server"))
                ? EnvType.CLIENT
                : EnvType.SERVER;
    }

    @Override
    public boolean isClassLoaded(String name) {
        return false;
    }

    @Override
    public Class<?> loadIntoTarget(String name) throws ClassNotFoundException {
        return Class.forName(name, true, target);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        return target.getResourceAsStream(name);
    }

    @Override
    public ClassLoader getTargetClassLoader() {
        return target;
    }

    @Override
    public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
        var resource = name.replace('.', '/') + ".class";
        try (var in = target.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Class not found: " + name);
            }
            return in.readAllBytes();
        }
    }

    @Override
    public Manifest getManifest(Path originPath) {
        if (!Files.isRegularFile(originPath)) {
            return null;
        }
        try (var jar = new JarFile(originPath.toFile())) {
            return jar.getManifest();
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean isDevelopment() {
        return false;
    }

    @Override
    public String getEntrypoint() {
        return "net.minecraft.server.Main";
    }

    @Override
    public List<Path> getClassPath() {
        return classPath;
    }
}
