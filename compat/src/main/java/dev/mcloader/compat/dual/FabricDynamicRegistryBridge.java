package dev.mcloader.compat.dual;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 Fabric 动态注册的 world registry 合并进 NeoForge 的 datapack registry 列表。
 *
 * <p>背景：fabric-api 26.3 通过 {@code DynamicRegistries.register(...)} 注册
 * {@code fabric:biome_modifier} 等动态 registry。原版里 {@code WorldLoaderMixin.modifyLoadedEntries()}
 * 会用 {@code DynamicRegistries.getWorldRegistries()} 替换传给 {@code RegistryDataLoader.load} 的列表。
 * NeoForge 26.3 给这个 {@code load} 增加了参数并重排了注入点，Fabric 的 mixin 在 NeoForge 游戏层里
 * 直接失效（"Scanned 0 target(s)"），于是 {@code fabric:biome_modifier} 从未进入 RegistryAccess，
 * 最终 {@code BiomeModificationImpl.finalizeWorldGen} 在
 * {@code registryAccess.lookupOrThrow(fabric:biome_modifier)} 处抛 "Missing registry"。
 *
 * <p>本类在 {@code RegistryDataLoader.load(...)} 的 HEAD 被 agent 调用，用反射读取 Fabric 的类
 * （它们位于 TCL 游戏层，工具本身在 system classloader，不能直接 import），按 registry key 去重后
 * 返回一个新的可变列表。工具不改两边任何源码，也不把自己变成 mod：这里只是一个静态桥接函数。
 */
public final class FabricDynamicRegistryBridge {

    /** 显式关闭该桥接（例如需要复现原冲突时）。 */
    public static final String DISABLE_PROPERTY = "mcloader.registryBridgeDisabled";

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");

    private static final String FABRIC_DYNAMIC_REGISTRIES =
            "net.fabricmc.fabric.api.event.registry.DynamicRegistries";

    /** DynamicRegistriesImpl 里只含 Fabric 新增 key 的集合，用来把 vanilla/NeoForge registry 排除掉。 */
    private static final String FABRIC_DYNAMIC_REGISTRIES_IMPL =
            "net.fabricmc.fabric.impl.registry.sync.DynamicRegistriesImpl";

    private static volatile boolean warned;

    private FabricDynamicRegistryBridge() {}

    /**
     * @param gameWorldRegistries NeoForge 已经算好的 world registry 列表（不可变）
     * @return 合并了 Fabric 动态 world registry 的新列表
     */
    public static List<?> mergeWorldRegistries(List<?> gameWorldRegistries) {
        if (!Boolean.getBoolean("mcloader.dual")
                || Boolean.getBoolean(DISABLE_PROPERTY)) {
            return gameWorldRegistries;
        }
        if (gameWorldRegistries == null) {
            return gameWorldRegistries;
        }

        var merged = new ArrayList<Object>(gameWorldRegistries);
        try {
            ClassLoader gameLoader = gameLoader(gameWorldRegistries);
            Class<?> fabricDynamic = Class.forName(FABRIC_DYNAMIC_REGISTRIES, true, gameLoader);
            Method getWorldRegistries = fabricDynamic.getMethod("getWorldRegistries");
            Object result = getWorldRegistries.invoke(null);
            if (!(result instanceof List<?> fabricRegistries) || fabricRegistries.isEmpty()) {
                return merged;
            }

            // 只处理"正在加载 world registry 列表"的那一次调用。
            // 同一个私有 load 还会被 reloadable registry 复用，那时列表里没有 vanilla world registry，
            // 若无条件合并会把整份 world 列表塞进去，触发 "Duplicated registry"。
            if (!isWorldRegistryLoad(gameWorldRegistries, gameLoader)) {
                return merged;
            }

            // 只补 Fabric 真正新增的 key；vanilla / NeoForge 自己的 registry 已经在列表里了。
            Set<Object> fabricOnlyKeys = fabricOnlyKeys(gameLoader);
            if (fabricOnlyKeys.isEmpty()) {
                return merged;
            }

            Set<Object> presentKeys = new HashSet<>();
            for (Object entry : merged) {
                var key = keyOf(entry);
                if (key != null) {
                    presentKeys.add(key);
                }
            }

            var added = new ArrayList<String>();
            for (Object entry : fabricRegistries) {
                var key = keyOf(entry);
                if (key == null || !fabricOnlyKeys.contains(key) || !presentKeys.add(key)) {
                    continue;
                }
                merged.add(entry);
                added.add(String.valueOf(key));
            }
            if (!added.isEmpty()) {
                LOGGER.info("registry bridge: +{} Fabric dynamic world registries {}", added.size(), added);
            }
            return merged;
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                LOGGER.warn("registry bridge unavailable", t);
            }
            return merged;
        }
    }

    /**
     * 判断这次 {@code load} 是否在加载 world registry 集合。
     *
     * <p>最可靠的是引用相等：world 路径传进来的就是 {@code RegistryDataLoader.WORLD_REGISTRIES}。
     * 拿不到该字段时退回内容判断：包含 {@code minecraft:worldgen/biome} 视为 world 集合。
     */
    private static boolean isWorldRegistryLoad(List<?> registries, ClassLoader gameLoader) {
        try {
            Class<?> loaderClass = Class.forName("net.minecraft.resources.RegistryDataLoader", false, gameLoader);
            var field = loaderClass.getDeclaredField("WORLD_REGISTRIES");
            field.setAccessible(true);
            Object worldRegistries = field.get(null);
            if (worldRegistries != null) {
                return worldRegistries == registries;
            }
        } catch (Throwable ignored) {
            // 字段不可达时走内容判断
        }
        for (Object entry : registries) {
            var key = keyOf(entry);
            if (key != null && String.valueOf(key).contains("worldgen/biome")) {
                return true;
            }
        }
        return false;
    }

    /** {@code DynamicRegistriesImpl.FABRIC_DYNAMIC_REGISTRY_KEYS}：只含 Fabric 新增的 key。 */
    private static Set<Object> fabricOnlyKeys(ClassLoader gameLoader) {
        try {
            Class<?> impl = Class.forName(FABRIC_DYNAMIC_REGISTRIES_IMPL, true, gameLoader);
            var field = impl.getDeclaredField("FABRIC_DYNAMIC_REGISTRY_KEYS");
            field.setAccessible(true);
            Object value = field.get(null);
            if (value instanceof Set<?> keys) {
                return new HashSet<>(keys);
            }
        } catch (Throwable ignored) {
            // 退化：不限制 key 集合（仅当语义仍是 world 集合时才可能发生）
        }
        return Set.of();
    }

    /**
     * 把 Fabric 侧写入的 Guava memoize supplier 包成 NeoForge 的 {@code Lazy}。
     *
     * <p>背景：fabric-biome-api 的 {@code BiomeModificationImpl} 通过 access widener
     * 直接改写 {@code ChunkGenerator.featuresPerStep}，写入的是
     * {@code Suppliers.memoize(...)}（Guava 实现）。NeoForge 26.3 给
     * {@code ChunkGenerator.refreshFeaturesPerStep()} 打了补丁，读取时
     * {@code checkcast net/neoforged/neoforge/common/util/Lazy} 再调
     * {@code invalidate()}——普通 Guava supplier 一进来就 ClassCastException。
     *
     * <p>{@code Lazy} 自身实现 {@code Supplier} 且提供 {@code Lazy.of(Supplier)} 工厂，
     * 所以在写入点包一层对两边都是透明的：Fabric 侧仍把它当 Supplier 用，
     * NeoForge 侧拿到的是它认识的 Lazy。这只影响 Fabric 发起的那一次写入；
     * NeoForge 自己的写入本来就是 Lazy。
     */
    public static Object wrapSupplierForNeoForge(Object supplier) {
        if (supplier == null) {
            return null;
        }
        try {
            // Lazy 必须从 TCL 解析：NeoForge 模块里的类型。supplier 本身可能由
            // system classloader 加载（vanilla 构造器里的 Suppliers.memoize），
            // 用 supplier.getClass().getClassLoader() 会找不到 Lazy。
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = supplier.getClass().getClassLoader();
            }
            var lazyClass = Class.forName("net.neoforged.neoforge.common.util.Lazy", false, loader);
            if (lazyClass.isInstance(supplier)) {
                return supplier;
            }
            var of = lazyClass.getMethod("of", java.util.function.Supplier.class);
            return of.invoke(null, supplier);
        } catch (Throwable t) {
            LOGGER.debug("supplier wrap unavailable ({}); returning original", t.toString());
            return supplier;
        }
    }

    /** 用反射调用 {@code RegistryData.key()}。 */
    private static Object keyOf(Object registryData) {
        if (registryData == null) {
            return null;
        }
        try {
            Method key = registryData.getClass().getMethod("key");
            if (!key.canAccess(registryData)) {
                key.setAccessible(true);
            }
            return key.invoke(registryData);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 优先用 TCCL（运行时是 NeoForge TCL），否则退回列表里游戏类的 classloader。
     * 绝不能用本类的 system classloader——它看不见 TCL 游戏层的 fabric-api 类。
     */
    private static ClassLoader gameLoader(List<?> gameWorldRegistries) {
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            return tccl;
        }
        for (Object entry : gameWorldRegistries) {
            if (entry != null && entry.getClass().getClassLoader() != null) {
                return entry.getClass().getClassLoader();
            }
        }
        return FabricDynamicRegistryBridge.class.getClassLoader();
    }

    /** 只记一次的跳过原因，避免刷屏。 */
    private static final java.util.Set<String> REPORTED_SKIPS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 判断一个数据加载异常是否由「缺失 convention tag（{@code c:} 命名空间）」引起。
     *
     * <p>这类失败是跨加载器/跨版本 tag 布局不一致的正常表现，不是数据写错。
     * 判断依据是异常链里的消息文本：{@code Missing tag: 'c:xxx'} /
     * {@code List must have contents} 后跟 {@code #c:xxx}。
     */
    public static boolean isMissingConventionTag(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                continue;
            }
            if (mentionsConventionTag(message)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static boolean mentionsConventionTag(String message) {
        // 形如：Missing tag: 'c:certus_quartz' / "#c:ores/certus_quartz" / #c:xxx
        var pattern = java.util.regex.Pattern.compile(
                "(?:Missing tag:?\\s*'?|#)(c:[a-z0-9_./-]+)");
        var matcher = pattern.matcher(message);
        return matcher.find();
    }

    /**
     * 在数据包加载失败时记录一次，便于用户知道哪些联动被跳过了。
     */
    public static void reportSkipped(String resourceKey, Throwable error) {
        String tag = firstConventionTag(error);
        String key = resourceKey + "|" + tag;
        if (REPORTED_SKIPS.add(key)) {
            LOGGER.warn("skipped {}: missing convention tag {} (cross-loader tag layout mismatch)",
                    resourceKey, tag);
        }
    }

    /** 沿着 cause 链找第一个 convention tag 名；外层的包装异常通常不带 tag 名。 */
    private static String firstConventionTag(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                if (t.getCause() == t) {
                    break;
                }
                continue;
            }
            var matcher = java.util.regex.Pattern.compile(
                    "(?:Missing tag:?\\s*'?|#)(c:[a-z0-9_./-]+)").matcher(message);
            if (matcher.find()) {
                return matcher.group(1);
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return "<unknown>";
    }


    /** {@code RegistryLoadTask.SKIPPED_ELEMENT_MARKER}，惰性解析后缓存。 */
    private static volatile Object skippedElementMarker;

    private static Object skippedMarker() {
        Object marker = skippedElementMarker;
        if (marker != null) {
            return marker;
        }
        try {
            var taskClass = Class.forName("net.minecraft.resources.RegistryLoadTask", false,
                    Thread.currentThread().getContextClassLoader());
            var field = taskClass.getDeclaredField("SKIPPED_ELEMENT_MARKER");
            field.setAccessible(true);
            marker = field.get(null);
            skippedElementMarker = marker;
            return marker;
        } catch (Throwable t) {
            LOGGER.debug("SKIPPED_ELEMENT_MARKER unavailable ({})", t.toString());
            return null;
        }
    }

    /**
     * 把「缺失 convention tag 引起的失败」降级成 {@code SKIPPED_ELEMENT_MARKER}。
     *
     * <p>调用点：{@code RegistryLoadTask.lambda$registerElements$2} 的入口。
     * 原逻辑是「非 marker 的异常一律记入 loadingErrors，最终抛 ReportedException」。
     * 这里把跨加载器 tag 布局不匹配导致的失败改写成 marker，等同于"这条不加载"。
     *
     * @param error 原始异常
     * @param pending 对应的 PendingRegistration（仅用于日志里的资源 id）
     * @return 原异常，或 marker
     */
    public static Exception downgradeMissingTag(Exception error, Object pending) {
        if (error == null) {
            return null;
        }
        var marker = skippedMarker();
        if (marker instanceof Exception markerException && markerException == error) {
            return error; // 已经是 marker
        }
        if (!isMissingConventionTag(error)) {
            return error;
        }
        if (marker instanceof Exception markerException) {
            reportSkipped(describeKey(pending), error);
            return markerException;
        }
        return error;
    }

    private static String describeKey(Object pending) {
        if (pending == null) {
            return "<unknown>";
        }
        try {
            var key = pending.getClass().getMethod("key").invoke(pending);
            return String.valueOf(key);
        } catch (Throwable t) {
            return String.valueOf(pending);
        }
    }
}
