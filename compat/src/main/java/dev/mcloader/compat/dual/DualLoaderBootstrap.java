package dev.mcloader.compat.dual;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import dev.mcloader.compat.DualLoaderProcessorProvider;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 双加载器协调器的入口。由 agent 织入到 {@code net.minecraft.server.Main.main} 的 HEAD，
 * 在 NeoForge 的 TransformingClassLoader 已经就位、游戏尚未开始加载模组内容时执行。
 *
 * <p>职责只有三件事：
 * <ol>
 *   <li>把 Fabric 的 launcher 换成由 NeoForge TCL 支撑的桥接实现；</li>
 *   <li>让 FabricLoaderImpl 自己完成 mod 发现、解析、冻结；</li>
 *   <li>调用 Fabric 入口点。不启动 Fabric 的 MixinBootstrap，也不启动游戏。</li>
 * </ol>
 */
public final class DualLoaderBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");
    private static final AtomicBoolean DONE = new AtomicBoolean();
    private static final AtomicBoolean ENTRYPOINTS_DONE = new AtomicBoolean();
    private static final AtomicBoolean CLIENT_ENTRYPOINTS_DONE = new AtomicBoolean();

    private DualLoaderBootstrap() {}

    public static void bootstrap(String side) {
        if (!DONE.compareAndSet(false, true)) {
            return;
        }
        // 环境标记：BridgeFabricLauncher.getEnvironmentType 按此返回 CLIENT/SERVER，
        // 决定 Fabric discovery 是否纳入 client-only 子 mod（screen/renderer 等）
        System.setProperty("mcloader.envSide", side);

        var classLoader = Thread.currentThread().getContextClassLoader();
        var modsDir = Path.of(System.getProperty("mcloader.fabricModsDir", "fabric-mods"));

        LOGGER.info("bootstrap: TCL={}, fabricMods={}",
                classLoader.getClass().getName(), modsDir.toAbsolutePath());

        // 防止 Fabric 的 MixinBootstrap 覆盖 NeoForge 已经设好的全局 Mixin 服务。
        // 我们根本不调用 FabricMixinBootstrap.init()，这里只是兜底。
        System.setProperty("mixin.service", "net.neoforged.fml.loading.mixin.FMLMixinService");
        System.setProperty("mixin.bootstrapService", "net.neoforged.fml.loading.mixin.FMLMixinServiceBootstrap");

        var launcher = new BridgeFabricLauncher(classLoader, modsDir);
        FabricLauncherBase.setLauncher(launcher);

        // Fabric Loader 自己扫目录做发现，不经过本工具的 FabricModSource。同一个 mod 的
        // Fabric 版和 NeoForge 版同时存在时，它会把 Fabric 版也列进来并实例化入口点，而那个
        // jar 已被 game layer 去重、类根本不在 classpath 上 → 启动直接失败。所以给它一个只含
        // 待桥接 jar 的暂存目录。无重复时 prepare 原样返回 modsDir，不改变现有行为。
        var fabricModsFolder = FabricModsStaging.prepare(modsDir);
        if (!fabricModsFolder.equals(modsDir)) {
            System.setProperty("fabric.modsFolder", fabricModsFolder.toString());
            LOGGER.info("fabric.modsFolder -> {} (staged: native NeoForge builds are excluded)",
                    fabricModsFolder);
        }

        var loader = FabricLoaderImpl.INSTANCE;
        loader.setGameProvider(new BridgeGameProvider(modsDir));
        loader.load();
        loader.freeze();

        var discoveredIds = FabricLoader.getInstance().getAllMods().stream()
                .map(m -> m.getMetadata().getId())
                .collect(Collectors.toSet());
        LOGGER.info("Fabric discovered {} mod(s): {}", discoveredIds.size(), discoveredIds);
        reconcileModSets(discoveredIds);
        LOGGER.info("hasEntrypoints(main)={}", loader.hasEntrypoints("main"));
        // 实证：fabric-resource-loader 的 OptionsMixin 在游戏初始化期访问 getGameDir，
        // 若这里为 null 说明 gameDir 传递链断了（BridgeGameProvider.getLaunchDirectory）
        LOGGER.info("gameDir after bootstrap = {}", loader.getGameDir());

        // 入口点必须等内置 registry 就绪后调用，且要落在 NeoForge 的 registry 解冻窗口里，
        // 否则真实 mod 的 Registry.register(...) 会撞 "already frozen"。
        // 具体位置由 ToolAgent 织入到 GameData.postRegisterEvents() 之前。
    }

    /**
     * 工具为了注册 Mixin/AW 会提前预读 Fabric mod 元数据；Fabric Loader 自己仍然是权威发现者。
     * 两边看到的 mod 集合不一致时，说明预读目录与实际加载目录不同，必须显式失败。
     */
    private static void reconcileModSets(Set<String> discoveredIds) {
        var bridged = DualLoaderProcessorProvider.bridgedModIds();
        var missing = bridged.stream().filter(id -> !discoveredIds.contains(id)).sorted().toList();
        if (!missing.isEmpty()) {
            var e = new IllegalStateException("Fabric Loader did not discover mods that the compatibility bridge "
                    + "pre-read for Mixin/AW: " + missing
                    + ". Check fabric.modsFolder / mcloader.fabricModsJar.dir.");
            LOGGER.error("reconcileModSets failed: bridged={}, discovered missing={}", bridged, missing, e);
            throw e;
        }
        LOGGER.info("mod set reconciled: {} bridged mod(s) are all present in Fabric Loader",
                bridged.size());
    }

    /**
     * 由 ASM 在 {@code CommonModLoader.begin()} 的 {@code gatherAndInitializeMods} 之后调用。
     *
     * <p>这个位置满足两个条件：内置 registry 已 {@code Bootstrap.bootStrap()}；
     * NeoForge 的 {@code freezeData()} 还没跑。真实 mod（Reborn Energy）在入口点里
     * {@code Registry.register(data_component_type, ...)} 才不会撞 frozen。
     *
     * <p>关键约束：**同一条入口点只能执行一次**。Fabric 有 "Class implements ModInitializer"
     * 和 "Class::staticMethod" 两种声明，前者用 {@code Object.class} 取，后者要用
     * {@code Runnable.class} 代理。如果两遍都全量调用，会在第二遍重复执行第一遍已经跑过的条目，
     * 表现为 {@code Packet type ... is already registered!} 或重复注册 data_component_type。
     * 所以两遍共用一个指纹集合，只执行没跑过的条目。
     */
    public static void invokeEntrypoints() {
        if (!ENTRYPOINTS_DONE.compareAndSet(false, true)) {
            return;
        }
        var loader = FabricLoaderImpl.INSTANCE;
        var executed = new HashSet<String>();

        invokeMainEntrypoints(loader, Object.class, executed, instance -> {
            LOGGER.debug("Fabric entrypoint: {}", instance.getClass().getName());
            invokeInitializerMethods(instance);
        });
        invokeMainEntrypoints(loader, Runnable.class, executed, Runnable::run);

    }

    /**
     * 客户端 entrypoint 必须在 {@link net.minecraft.client.Minecraft} 实例创建之后调用：
     * TechRebornClient 在 onInitializeClient 里注册按键，Fabric 的
     * KeyMappingRegistryImpl 会读 {@code Minecraft.getInstance().options}，
     * 在 GameData.postRegisterEvents 阶段调用仍是 null，会直接 NPE。
     *
     * <p>由 agent 织入 Minecraft(GameConfig) 构造器的 new Options 之前。此时
     * Minecraft.instance 已赋值，Fabric 的 KeyMappingRegistryImpl 仍接受注册
     * （它要求 options == null），而 GuiRenderer/GameRenderer 与 item model
     * 解析（ClientItemInfoLoader）还没开始，注册时机刚好。
     */
    public static void invokeClientEntrypoints() {
        if (!CLIENT_ENTRYPOINTS_DONE.compareAndSet(false, true)) {
            return;
        }
        if (!"client".equals(System.getProperty("mcloader.envSide"))) {
            return;
        }
        var loader = FabricLoaderImpl.INSTANCE;
        LOGGER.info("hasEntrypoints(client)={}", loader.hasEntrypoints("client"));
        var executed = new HashSet<String>();
        invokeEntrypointsFor(loader, "client", Object.class, executed, instance -> {
            LOGGER.info("Fabric client entrypoint: {}", instance.getClass().getName());
            invokeInitializerMethods(instance);
        });
        invokeEntrypointsFor(loader, "client", Runnable.class, executed, Runnable::run);
    }

    private static <T> void invokeMainEntrypoints(
            FabricLoaderImpl loader, Class<T> type, Set<String> executed, Consumer<T> consumer) {
        invokeEntrypointsFor(loader, "main", type, executed, consumer);
    }

    private static <T> void invokeEntrypointsFor(
            FabricLoaderImpl loader, String key, Class<T> type,
            Set<String> executed, Consumer<T> consumer) {
        var failures = new ArrayList<String>();
        var mismatched = 0;

        // 直接遍历 container 而不是 loader.invokeEntrypoints：后者的 consumer 只拿到实例，
        // 拿不到 provider，无法做"同一条入口点只跑一次"的去重，也无法把失败精确归属到 mod。
        for (var entry : loader.getEntrypointContainers(key, type)) {
            T value;
            try {
                value = entry.getEntrypoint();
            } catch (Throwable t) {
                if (onlyTypeMismatch(t)) {
                    mismatched++;
                    continue; // 这一遍不适配该条目，交给另一遍类型
                }
                failures.add(entry.getProvider().getMetadata().getId() + ": " + rootMessage(t));
                continue;
            }
            var fingerprint = entry.getProvider().getMetadata().getId()
                    + "#" + (value == null ? "null" : value.getClass().getName());
            if (!executed.add(fingerprint)) {
                continue; // 另一遍已经执行过这条入口点
            }
            try {
                consumer.accept(value);
            } catch (Throwable t) {
                if (onlyTypeMismatch(t)) {
                    mismatched++;
                    continue;
                }
                var provider = entry.getProvider().getMetadata().getId();
                failures.add(provider + ": " + rootMessage(t));
                // 真实 mod 初始化失败必须留完整堆栈，否则只能看到一句 message，
                // 定位时会退化成"猜哪条 mixin 没生效"。
                LOGGER.error("Fabric entrypoint {} from {} failed", value.getClass().getName(), provider, t);
            }
        }

        if (mismatched > 0) {
            LOGGER.debug("{} entrypoint(s) not assignable to {} were skipped by design",
                    mismatched, type.getSimpleName());
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("Fabric entrypoints failed for " + type.getSimpleName()
                    + ": " + failures);
        }
    }

    private static String rootMessage(Throwable t) {
        var current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        var message = current.getMessage();
        return message == null || message.isBlank()
                ? current.getClass().getName()
                : message;
    }

    /** 只有整条异常链都是 DefaultLanguageAdapter 的类型适配错误时才过滤。 */
    private static boolean onlyTypeMismatch(Throwable throwable) {
        if (throwable == null) {
            return true;
        }
        if (isDirectTypeMismatch(throwable)) {
            return true;
        }
        var hasChild = false;
        for (var suppressed : throwable.getSuppressed()) {
            hasChild = true;
            if (!onlyTypeMismatch(suppressed)) {
                return false;
            }
        }
        if (throwable.getCause() != null && throwable.getCause() != throwable) {
            hasChild = true;
            if (!onlyTypeMismatch(throwable.getCause())) {
                return false;
            }
        }
        return hasChild;
    }

    private static boolean isDirectTypeMismatch(Throwable throwable) {
        var message = String.valueOf(throwable.getMessage());
        return throwable.getClass().getName().endsWith("LanguageAdapterException")
                && (message.contains("Cannot proxy method")
                        || message.contains("cannot be cast to")
                        || message.contains("cannot be cast"));
    }

    /**
     * 用 Object.class 作为 entrypoint 类型，避免工具 jar 编译期依赖 fabric-api。
     * 运行期按方法名调用通用 / 服务端初始化方法；客户端专用入口点在这里跳过。
     */
    private static void invokeInitializerMethods(Object instance) {
        var invoked = false;
        try {
            for (var method : instance.getClass().getMethods()) {
                var name = method.getName();
                if (method.getParameterCount() != 0
                        || (method.getModifiers() & java.lang.reflect.Modifier.STATIC) != 0) {
                    continue;
                }
                if (!"onInitialize".equals(name)
                        && !"onInitializeClient".equals(name)
                        && !"onInitializeServer".equals(name)
                        && !"onInitializeDedicatedServer".equals(name)) {
                    continue;
                }
                method.invoke(instance);
                invoked = true;
                LOGGER.debug("invoked {} on {}", name, instance.getClass().getName());
            }
        } catch (java.lang.reflect.InvocationTargetException e) {
            // 必须把 target 异常抛出来：吞掉会让"mod 初始化失败"变成"启动成功但功能缺失"，
            // 这类静默失败在真实 mod 上极难排查。堆栈交给 slf4j，由日志后端决定落盘方式。
            var target = e.getTargetException();
            throw new IllegalStateException("Fabric initializer " + instance.getClass().getName()
                    + " failed: " + rootMessage(target), target);
        } catch (Throwable t) {
            throw new IllegalStateException("Fabric initializer " + instance.getClass().getName()
                    + " failed: " + rootMessage(t), t);
        }
        if (!invoked) {
            LOGGER.debug("no server-side initializer on {}", instance.getClass().getName());
        }
    }
}
