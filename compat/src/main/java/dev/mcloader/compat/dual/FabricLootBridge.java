package dev.mcloader.compat.dual;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcloader.compat.ToolAgent;

/**
 * 桥接 Fabric 的 LootTableEvents.REPLACE / MODIFY 到 NeoForge 26.3 的 loot 数据加载流程。
 *
 * <p>背景：fabric-loot-api-v3 的 {@code ReloadableServerRegistriesMixin#modifyLootTables}
 * 是 {@code @WrapOperation}，拦 {@code reload} 里的 {@code RegistryDataLoader.load(4 参)}。
 * NeoForge 26.3 的 {@code reload} 已扁平化为直接调 {@code load(5 参)}（第 5 参
 * {@code List<Registry.PendingTags<?>>}），4 参调用点消失 → Scanned 0 target。
 * ForgifiedFabricAPI 26.1.2 的方案（注入 {@code lambda$scheduleRegistryLoad$0} 里的
 * {@code Map.forEach}）在 26.3 也失效——{@code ReloadableServerRegistries} 已重构，
 * {@code lambda$scheduleRegistryLoad$0} 不复存在。
 *
 * <p>26.3 的等价窗口：{@code RegistryLoadTask$PendingRegistration.loadFromResource} 是
 * 单个数据包资源的解析终点（public static，参数含 {@code RegistryOps} 与
 * {@code ResourceKey<T>}，返回 {@code Either<T, Exception>}），LootTable JSON 在此解析成
 * 对象、尚未进入 WritableRegistry。在其每个 ARETURN 前插入
 * {@code FabricLootBridge.modifyLootTable(either, key, ops)}：
 * 对 {@code Either.left} 且值是 {@code LootTable} 的结果触发 REPLACE / MODIFY 事件，
 * 返回修改后的 {@code Either.left(新表)}。registry 在此之后才冻结，Fabric 与 NeoForge
 * 两套修改语义叠加，不是二选一。
 *
 * <p>已知降级：{@code LootTableSource} 无法区分来源（FFAPI 26.1 靠
 * {@code SimpleJsonResourceReloadListenerMixin} 填 ThreadLocal，其注入点在 26.3 同样失效），
 * 事件回调统一收到 {@code DATA_PACK}。REPLACE 返回 null 表示不替换，与 Fabric 原语义一致。
 *
 * <p>实现模式与其他 Bridge 一致：{@code Object} 参数 + TCCL {@code Class.forName}
 * 解析 Minecraft/Fabric 类；loot API 不在场时优雅降级，原样返回。
 */
public final class FabricLootBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    /** 异常降级只报一次，避免每个数据包资源刷一行。 */
    private static volatile boolean failureLogged;

    /** 首个成功走完事件链的 loot 表打一条 info，证明桥真的在工作。 */
    private static volatile boolean successLogged;

    private FabricLootBridge() {}

    /**
     * 对 {@code roots} 及其全部父类/接口做模块开放——JPMS 访问检查按
     * {@code Method} 的 declaring class 定位包，invoker 的实现类（如
     * {@code StableArrayBackedEvent}）与接口 {@code Event} 可能分属
     * impl/api 两个包，只开单个类所在包会漏。
     */
    private static void openModuleHierarchy(Class<?>... roots) {
        java.util.LinkedHashSet<Class<?>> all = new java.util.LinkedHashSet<>();
        java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<>(java.util.List.of(roots));
        while (!queue.isEmpty()) {
            Class<?> c = queue.poll();
            if (c == null || !all.add(c)) {
                continue;
            }
            Class<?> sup = c.getSuperclass();
            if (sup != null) {
                queue.add(sup);
            }
            for (Class<?> i : c.getInterfaces()) {
                queue.add(i);
            }
        }
        ToolAgent.ensureModuleOpen(all.toArray(new Class<?>[0]));
    }

    /**
     * 修正单个解析完成的 loot 表。
     *
     * @param either {@code Either<LootTable, Exception>} 解析结果
     * @param key    资源键（如 {@code minecraft:blocks/dirt}）
     * @param ops    解析用的 {@code RegistryOps}
     * @return 事件链处理后的结果；原样返回表示未修改
     */
    public static Object modifyLootTable(Object either, Object key, Object ops) {
        String step = "resolve Either/left";
        try {
            ClassLoader tcl = Thread.currentThread().getContextClassLoader();

            // Either.left() 返回 java.util.Optional（DFU Either 没有 isLeft()）
            Class<?> eitherClass = Class.forName("com.mojang.datafixers.util.Either", true, tcl);
            Object leftOpt = eitherClass.getMethod("left").invoke(either);
            boolean isLeft = (boolean) leftOpt.getClass().getMethod("isPresent").invoke(leftOpt);
            if (!isLeft) {
                return either;
            }
            // Optional.get() 在新 JDK 已 deprecate for removal，用 orElse(null) 取值
            Object table = leftOpt.getClass().getMethod("orElse", Object.class)
                    .invoke(leftOpt, (Object) null);
            if (table == null) {
                return either;
            }

            Class<?> lootTableClass = Class.forName(
                    "net.minecraft.world.level.storage.loot.LootTable", true, tcl);
            if (!lootTableClass.isInstance(table)) {
                return either; // 不是 loot registry 的元素（本方法所有 registry 共用）
            }

            // provider：从 RegistryOps 提取（NeoForge CommonHooks 工具）
            Object provider = extractLookupProvider(ops);

            // 事件与工具类
            Class<?> eventsClass = Class.forName(
                    "net.fabricmc.fabric.api.loot.v3.LootTableEvents", true, tcl);
            Class<?> sourceClass = Class.forName(
                    "net.fabricmc.fabric.api.loot.v3.LootTableSource", true, tcl);
            Object dataPack = Enum.valueOf(
                    (Class<? extends Enum>) sourceClass.asSubclass(Enum.class), "DATA_PACK");
            Class<?> builderUtil = Class.forName(
                    "net.fabricmc.fabric.api.loot.v3.FabricLootTableBuilder", true, tcl);

            // Fabric API 是 JPMS 命名模块，impl 包不 exports——反射前先对宿主模块开包。
            // REPLACE：非 null 则以替换结果为准
            step = "openModuleHierarchy(api)";
            openModuleHierarchy(eventsClass, sourceClass, builderUtil);
            step = "getField REPLACE";
            Object replaceEvent = eventsClass.getField("REPLACE").get(null);
            step = "openModuleHierarchy(replaceEvent)";
            openModuleHierarchy(replaceEvent.getClass());
            step = "invoke invoker REPLACE";
            var invokerMethod = replaceEvent.getClass().getMethod("invoker");
            invokerMethod.setAccessible(true); // opens 已就位；invoke 跳过跨模块访问检查
            Object replaceInvoker = invokerMethod.invoke(replaceEvent);
            step = "openModuleHierarchy(replaceInvoker)";
            openModuleHierarchy(replaceInvoker.getClass());
            step = "invoke replaceLootTable";
            var replaceMethod = replaceInvoker.getClass()
                    .getMethod("replaceLootTable",
                            Class.forName("net.minecraft.resources.ResourceKey", true, tcl),
                            lootTableClass,
                            sourceClass,
                            Class.forName("net.minecraft.core.HolderLookup$Provider", true, tcl));
            replaceMethod.setAccessible(true);
            Object replacement = replaceMethod.invoke(replaceInvoker, key, table, dataPack, provider);
            if (replacement != null) {
                table = replacement;
                dataPack = Enum.valueOf(
                        (Class<? extends Enum>) sourceClass.asSubclass(Enum.class), "REPLACED");
                LOGGER.debug("loot bridge: REPLACE fired for {} (source now REPLACED)", key);
            }

            // MODIFY：copyOf → builder → build
            step = "invoke copyOf";
            Object builder = builderUtil.getMethod("copyOf", lootTableClass).invoke(null, table);
            step = "getField MODIFY";
            Object modifyEvent = eventsClass.getField("MODIFY").get(null);
            step = "openModuleHierarchy(modifyEvent)";
            openModuleHierarchy(modifyEvent.getClass());
            step = "invoke invoker MODIFY";
            var modifyInvokerMethod = modifyEvent.getClass().getMethod("invoker");
            modifyInvokerMethod.setAccessible(true);
            Object modifyInvoker = modifyInvokerMethod.invoke(modifyEvent);
            step = "openModuleHierarchy(modifyInvoker)";
            openModuleHierarchy(modifyInvoker.getClass());
            Class<?> builderClass = Class.forName(
                    "net.minecraft.world.level.storage.loot.LootTable$Builder", true, tcl);
            step = "invoke modifyLootTable";
            var modifyMethod = modifyInvoker.getClass()
                    .getMethod("modifyLootTable",
                            Class.forName("net.minecraft.resources.ResourceKey", true, tcl),
                            builderClass,
                            sourceClass,
                            Class.forName("net.minecraft.core.HolderLookup$Provider", true, tcl));
            modifyMethod.setAccessible(true);
            modifyMethod.invoke(modifyInvoker, key, builder, dataPack, provider);
            step = "invoke build";
            Object newTable = builder.getClass().getMethod("build").invoke(builder);

            LOGGER.debug("loot bridge: MODIFY fired for {} (events -> LootTableEvents chain)", key);
            if (!successLogged) {
                successLogged = true;
                LOGGER.info("loot bridge: first loot table processed ("
                        + key + ") — LootTableEvents REPLACE/MODIFY chain OK");
            }
            return eitherClass.getMethod("left", Object.class).invoke(null, newTable);
        } catch (Throwable t) {
            // loot API 不在场或事件触发失败：保持原解析结果，不影响数据包加载
            if (!failureLogged) {
                failureLogged = true;
                Throwable root = t;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                LOGGER.info("loot bridge: degraded to pass-through at step [" + step + "] ("
                        + t.getClass().getSimpleName() + " / root cause: " + root + ")", root);
            }
            return either;
        }
    }

    /** {@code CommonHooks.extractLookupProvider(RegistryOps)} 的反射封装 + 合成 fallback。 */
    private static Object extractLookupProvider(Object ops) throws Exception {
        ClassLoader tcl = Thread.currentThread().getContextClassLoader();
        Class<?> opsClass = Class.forName("net.minecraft.resources.RegistryOps", true, tcl);
        try {
            Class<?> hooks = Class.forName("net.neoforged.neoforge.common.CommonHooks", true, tcl);
            return hooks.getMethod("extractLookupProvider", opsClass).invoke(null, ops);
        } catch (Exception e) {
            // fallback：从 RegistryInfoLookup 的 map 合成
        }
        Class<?> lookupClass = Class.forName("net.minecraft.core.HolderLookup$RegistryLookup", true, tcl);
        Object infoLookup = opsClass.getField("lookupProvider").get(ops);
        java.util.Map<?, ?> fullLookups = null;
        for (java.lang.reflect.Field f : infoLookup.getClass().getDeclaredFields()) {
            if (!java.util.Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            f.setAccessible(true);
            java.util.Map<?, ?> candidate = (java.util.Map<?, ?>) f.get(infoLookup);
            if ("val$fullLookups".equals(f.getName())) {
                fullLookups = candidate; // 精确匹配，覆盖之前的启发式结果
                break;
            }
            if (fullLookups == null) {
                fullLookups = candidate;
            }
        }
        if (fullLookups == null || fullLookups.isEmpty()) {
            throw new IllegalStateException("no fullLookups map on " + infoLookup.getClass().getName());
        }
        java.util.List<Object> lookups = new java.util.ArrayList<>();
        for (Object v : fullLookups.values()) {
            if (lookupClass.isInstance(v)) {
                lookups.add(v);
            }
        }
        if (lookups.isEmpty()) {
            throw new IllegalStateException("fullLookups holds no RegistryLookup entries");
        }
        Class<?> providerClass = Class.forName("net.minecraft.core.HolderLookup$Provider", true, tcl);
        return providerClass.getMethod("create", java.util.stream.Stream.class)
                .invoke(null, lookups.stream());
    }

    /**
     * LootTableEvents.ALL_LOADED（Rule 38 后半边）：在
     * {@code ResourceManagerRegistryLoadTask.lambda$load$3} 收尾（元素已注册、
     * tags 已加载）时触发，随后补上 fabric 侧 {@code FabricLootTable.fabric$setHolder}
     * （被 DROP 的 {@code ReloadableServerRegistriesMixin#modifyLootTables} 的另一半职责）。
     *
     * <p>26.3 的 {@code lambda$reload$0} 没有捕获 resourceManager，所以织入点选在
     * {@code ResourceManagerRegistryLoadTask.lambda$load$3}——task 上同时有
     * {@code resourceManager} 字段与 {@code registryKey()}，语义窗口（单 registry
     * 加载完成）也恰好与 ALL_LOADED 对齐。仅当 registry 是 LOOT_TABLE 时触发。
     */
    public static void allLoaded(Object task) {
        try {
            ClassLoader tcl = Thread.currentThread().getContextClassLoader();
            Class<?> registriesClass = Class.forName("net.minecraft.core.registries.Registries", true, tcl);
            Object lootTableKey = registriesClass.getField("LOOT_TABLE").get(null);

            // task.registryKey() != Registries.LOOT_TABLE → 跳过（本方法每个 registry task 都会进）
            java.lang.reflect.Method keyMethod = null;
            for (Class<?> c = task.getClass(); c != null && keyMethod == null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals("registryKey") && m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        keyMethod = m;
                        break;
                    }
                }
            }
            if (keyMethod == null) {
                return;
            }
            Object taskKey = keyMethod.invoke(task);
            if (!taskKey.equals(lootTableKey)) {
                return;
            }

            // private final resourceManager 字段
            Object resourceManager = null;
            for (java.lang.reflect.Field f : task.getClass().getDeclaredFields()) {
                if (f.getName().equals("resourceManager")
                        || f.getType().getName().equals("net.minecraft.server.packs.resources.ResourceManager")) {
                    f.setAccessible(true);
                    resourceManager = f.get(task);
                    break;
                }
            }

            // protected final registry（RegistryLoadTask，父类字段）
            Object registry = null;
            for (Class<?> c = task.getClass(); c != null && registry == null; c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getName().equals("registry")) {
                        f.setAccessible(true);
                        registry = f.get(task);
                        break;
                    }
                }
            }
            if (resourceManager == null || registry == null) {
                return;
            }

            Class<?> eventsClass = Class.forName("net.fabricmc.fabric.api.loot.v3.LootTableEvents", true, tcl);
            Object allLoadedEvent = eventsClass.getField("ALL_LOADED").get(null);
            openModuleHierarchy(allLoadedEvent.getClass());
            var invokerMethod = allLoadedEvent.getClass().getMethod("invoker");
            invokerMethod.setAccessible(true);
            Object invoker = invokerMethod.invoke(allLoadedEvent);
            openModuleHierarchy(invoker.getClass());

            Class<?> registryClass = Class.forName("net.minecraft.core.Registry", true, tcl);
            Class<?> resourceManagerClass = Class.forName(
                    "net.minecraft.server.packs.resources.ResourceManager", true, tcl);
            var loadedMethod = invoker.getClass()
                    .getMethod("onLootTablesLoaded", resourceManagerClass, registryClass);
            loadedMethod.setAccessible(true); // opens 已就位；invoke 跳过跨模块访问检查
            loadedMethod.invoke(invoker, resourceManager, registry);

            // fabric$setHolder：FabricLootTable 接口（impl.loot 包），给 getHolder() 支持
            Class<?> fabricLootTableClass = Class.forName(
                    "net.fabricmc.fabric.impl.loot.FabricLootTable", true, tcl);
            ToolAgent.ensureModuleOpen(fabricLootTableClass);
            Object listElements = registryClass.getMethod("listElements").invoke(registry);
            Class<?> streamClass = Class.forName("java.util.stream.Stream", true, tcl);
            Object iterator = streamClass.getMethod("iterator").invoke(listElements);
            Class<?> holderClass = Class.forName("net.minecraft.core.Holder", true, tcl);
            Class<?> holderReferenceClass = Class.forName("net.minecraft.core.Holder$Reference", true, tcl);
            var setHolderMethod = fabricLootTableClass.getMethod("fabric$setHolder", holderClass);
            setHolderMethod.setAccessible(true);
            for (java.util.Iterator<?> it = (java.util.Iterator<?>) iterator; it.hasNext(); ) {
                Object reference = it.next();
                Object value = holderReferenceClass.getMethod("value").invoke(reference);
                if (fabricLootTableClass.isInstance(value)) {
                    setHolderMethod.invoke(value, reference);
                }
            }

            LOGGER.info("loot bridge: ALL_LOADED fired ("
                    + taskKey + "), fabric$setHolder applied");
        } catch (Throwable t) {
            if (!allLoadedFailureLogged) {
                allLoadedFailureLogged = true;
                Throwable root = t;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                LOGGER.info("loot bridge: ALL_LOADED degraded (" + t.getClass().getSimpleName()
                        + " / root cause: " + root + ")", root);
            }
        }
    }

    private static volatile boolean allLoadedFailureLogged;
}
