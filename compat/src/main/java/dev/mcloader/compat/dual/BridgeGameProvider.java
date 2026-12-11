package dev.mcloader.compat.dual;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.game.patch.GameTransformer;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.util.Arguments;

/**
 * 双加载器模式下的 Fabric GameProvider 桩。
 *
 * <p>它不定位、不启动游戏——游戏由 NeoForge 启动；它只向 FabricLoaderImpl 提供
 * 26.3 的版本信息与 mods 目录，让 Fabric 自己的发现/解析/入口点流程能跑起来。
 * BuiltinTransform 返回空集，因为 AW 由 NeoForge 侧的统一处理器施加，
 * 环境剥离 NeoForge 自有等价机制，不能让 Fabric 再做一遍。
 */
public final class BridgeGameProvider implements GameProvider {
    private final Path modsDir;
    private final Arguments arguments = new Arguments();

    public BridgeGameProvider(Path modsDir) {
        this.modsDir = modsDir;
    }

    @Override
    public String getGameId() {
        return "minecraft";
    }

    @Override
    public String getGameName() {
        return "Minecraft";
    }

    @Override
    public String getRawGameVersion() {
        return "26.3";
    }

    @Override
    public String getNormalizedGameVersion() {
        return "26.3";
    }

    @Override
    public Collection<GameProvider.BuiltinMod> getBuiltinMods() {
        // Fabric 的依赖解析需要一个 "minecraft" 候选；NeoForge 已经把游戏类准备好了，
        // 这里只声明版本，让 fabric-api 这类声明 minecraft ~26.3 的 mod 能通过解析。
        var metadata = new net.fabricmc.loader.impl.metadata.BuiltinModMetadata.Builder("minecraft", "26.3")
                .setName("Minecraft")
                .build();
        return List.of(new GameProvider.BuiltinMod(List.of(modsDir), metadata));
    }

    @Override
    public String getEntrypoint() {
        return "net.minecraft.server.Main";
    }

    @Override
    public Path getLaunchDirectory() {
        return modsDir.getParent() == null ? Path.of(".") : modsDir.getParent();
    }

    @Override
    public boolean requiresUrlClassLoader() {
        return false;
    }

    @Override
    public Set<BuiltinTransform> getBuiltinTransforms(String className) {
        return Set.of();
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public boolean locateGame(FabricLauncher launcher, String[] args) {
        return true;
    }

    @Override
    public void initialize(FabricLauncher launcher) {}

    @Override
    public GameTransformer getEntrypointTransformer() {
        return null;
    }

    @Override
    public void unlockClassPath(FabricLauncher launcher) {}

    @Override
    public void launch(ClassLoader loader) {
        // 故意不启动游戏
    }

    @Override
    public Arguments getArguments() {
        return arguments;
    }

    @Override
    public String[] getLaunchArguments(boolean sanitize) {
        return new String[0];
    }

    @Override
    public String getRuntimeNamespace(String defaultNs) {
        return defaultNs;
    }

    @Override
    public String getDefaultModDistributionNamespace(String defaultNs) {
        return defaultNs;
    }
}
