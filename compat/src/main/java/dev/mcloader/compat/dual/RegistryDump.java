package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进世界之后打一份注册表统计，用来回答"Fabric mod 到底加载了什么"。
 *
 * <p>注入点：{@code MinecraftServer#tickServer} 入口，一次性触发。
 * 此时注册表已冻结、数据包已加载、世界已就绪，是最能说明问题的时刻。
 *
 * <p>全部走反射：本类在 app loader，注册表类在游戏层，直接引用类型编译不过。
 * 只跑一次，反射开销无所谓。
 */
public final class RegistryDump {
    private static final AtomicBoolean DONE = new AtomicBoolean();

    private static final String[] REGISTRIES = {
        "BLOCK", "ITEM", "BLOCK_ENTITY_TYPE", "ENTITY_TYPE", "FLUID",
        "MENU", "RECIPE_TYPE", "RECIPE_SERIALIZER", "SOUND_EVENT",
        "PARTICLE_TYPE", "CREATIVE_MODE_TAB", "MOB_EFFECT", "ATTRIBUTE",
        "DATA_COMPONENT_TYPE", "POTION", "ENCHANTMENT",
        // 注意：故意不放 "RECIPE"。配方式是数据包驱动的，BuiltInRegistries.RECIPE
        // 永远是空的，打出来只会误导。真实数字见下面的 RECIPE(recipe manager)。
    };

    private RegistryDump() {
    }

    public static void onServerTick(Object server) {
        if (!DONE.compareAndSet(false, true)) {
            return;
        }
        try {
            dump(server);
        } catch (Throwable t) {
            log("registry dump failed: " + t);
        }
    }

    private static void dump(Object server) throws Exception {
        ClassLoader loader = server.getClass().getClassLoader();
        Class<?> bir = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false, loader);
        Class<?> registryClass = Class.forName("net.minecraft.core.Registry", false, loader);
        // minecraft 是命名模块，反射前先把这两个包对我们开放。
        dev.mcloader.compat.ToolAgent.ensureModuleOpen(bir, registryClass);
        Method keySet = registryClass.getMethod("keySet");

        log("==== registry dump (mod content actually registered) ====");
        for (String fieldName : REGISTRIES) {
            Object registry;
            try {
                Field f = bir.getField(fieldName);
                registry = f.get(null);
            } catch (NoSuchFieldException e) {
                continue;
            }
            if (registry == null) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Set<Object> keys = (Set<Object>) keySet.invoke(registry);
            if (keys == null) {
                continue;
            }
            Map<String, Integer> byNs = new TreeMap<>();
            for (Object key : keys) {
                byNs.merge(namespaceOf(key), 1, Integer::sum);
            }
            List<String> modded = new ArrayList<>();
            for (var e : byNs.entrySet()) {
                if (!"minecraft".equals(e.getKey())) {
                    modded.add(e.getKey() + "=" + e.getValue());
                }
            }
            log(String.format("%-22s total=%-6d minecraft=%-6d modded: %s",
                    fieldName, keys.size(), byNs.getOrDefault("minecraft", 0),
                    modded.isEmpty() ? "(none)" : String.join(", ", modded)));
        }

        dumpRecipes(server, loader);
        dumpCreativeTabs(server, loader);
        dumpInterfaceDiagnostics(server);
        log("==== end registry dump ====");
    }

    /**
     * 一次性诊断：NeoForge 的 {@code ILivingEntityExtension.self()} 解析状态。
     *
     * <p>dual86 进世界后第一条实体 tick 就崩：
     * <pre>
     *   AbstractMethodError: Receiver class ...Cod does not define or inherit an
     *   implementation of the resolved method 'LivingEntity self()'
     *   of interface ILivingEntityExtension
     *     at ILivingEntityExtension.canDrownInFluidType(ILivingEntityExtension.java:55)
     * </pre>
     * 该接口的 {@code self()} 在 jar 里是 public default（有方法体），
     * 所以要么运行时接口被改写成 abstract，要么 {@code LivingEntity} 的
     * 接口列表里丢了它。这里把两个事实都打出来，避免再靠猜。
     */
    private static void dumpInterfaceDiagnostics(Object server) {
        try {
            ClassLoader loader = server.getClass().getClassLoader();
            Class<?> iface = Class.forName(
                    "net.neoforged.neoforge.common.extensions.ILivingEntityExtension", false, loader);
            Class<?> living = Class.forName("net.minecraft.world.entity.LivingEntity", false, loader);
            Class<?> cod = Class.forName("net.minecraft.world.entity.animal.fish.Cod", false, loader);

            Method self = iface.getMethod("self");
            log(String.format("diag ILivingEntityExtension.self: default=%s abstract=%s",
                    self.isDefault(), java.lang.reflect.Modifier.isAbstract(self.getModifiers())));
            log("diag ILivingEntityExtension interfaces = " + java.util.Arrays.toString(iface.getInterfaces()));

            boolean livingImpl = iface.isAssignableFrom(living);
            log("diag LivingEntity implements ILivingEntityExtension = " + livingImpl);
            log("diag LivingEntity interfaces = "
                    + java.util.Arrays.toString(living.getInterfaces()));
            // 直接在 LivingEntity 上找 self()，看是继承到了默认实现还是根本没有
            try {
                Method m = living.getMethod("self");
                log("diag LivingEntity.getMethod(self) -> declaring=" + m.getDeclaringClass().getName()
                        + " default=" + m.isDefault());
            } catch (NoSuchMethodException e) {
                log("diag LivingEntity.getMethod(self) -> NoSuchMethodException");
            }

            log("diag Cod implements ILivingEntityExtension = " + iface.isAssignableFrom(cod));
            try {
                Method m = cod.getMethod("self");
                log("diag Cod.getMethod(self) -> declaring=" + m.getDeclaringClass().getName()
                        + " default=" + m.isDefault());
            } catch (NoSuchMethodException e) {
                log("diag Cod.getMethod(self) -> NoSuchMethodException");
            }

            // 双加载器下最容易出事的是"同一个名字的类被两个 loader 各定义一份"，
            // 这里把 loader 身份和父类链一起打出来，避免再靠猜。
            log("diag loader(ILivingEntityExtension) = " + loaderId(iface));
            log("diag loader(LivingEntity)           = " + loaderId(living));
            log("diag loader(Cod)                    = " + loaderId(cod));
            StringBuilder chain = new StringBuilder();
            for (Class<?> c = cod; c != null; c = c.getSuperclass()) {
                chain.append(c.getSimpleName()).append(" -> ");
            }
            log("diag Cod superclass chain = " + chain + "null");
            // LivingEntity 上 self() 是否已经有具体方法体（桥接生效的直接证据）
            try {
                Method m = living.getDeclaredMethod("self");
                log("diag LivingEntity DECLARES self -> modifiers="
                        + java.lang.reflect.Modifier.toString(m.getModifiers())
                        + " bridge=" + m.isBridge() + " synthetic=" + m.isSynthetic());
            } catch (NoSuchMethodException e) {
                log("diag LivingEntity does NOT declare self (still relying on interface default)");
            }
        } catch (Throwable t) {
            log("diag failed: " + t);
        }
    }

    private static String loaderId(Class<?> c) {
        ClassLoader l = c.getClassLoader();
        if (l == null) {
            return "<bootstrap>";
        }
        return l.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(l));
    }

    /**
     * 统计数据包驱动的配方。
     *
     * <p>注意 {@code BuiltInRegistries.RECIPE} 永远是空的 —— 配方不是静态注册表，
     * 而是数据包在 {@code /reload} 时灌进 {@code RecipeManager} 的。所以上面
     * REGISTRIES 循环里那行 {@code RECIPE total=0} 是正常的，真正的数字必须
     * 从 {@code server.getRecipeManager().getRecipes()} 取。
     *
     * <p>旧实现只接受 {@code Map} 返回值，而 {@code getRecipes()} 返回
     * {@code Collection<RecipeHolder<?>>}，于是被直接跳过、永远打印 total=0
     * （dual83 的假象）。这里按 Collection 走 {@code RecipeHolder#id()}
     * → {@code ResourceKey#identifier()} 取命名空间。
     */
    private static void dumpRecipes(Object server, ClassLoader loader) {
        try {
            Method getRecipeManager = server.getClass().getMethod("getRecipeManager");
            Object rm = getRecipeManager.invoke(server);
            if (rm == null) {
                log("RECIPE                 (recipe manager not ready)");
                return;
            }

            Object recipes = null;
            for (Method m : rm.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && "getRecipes".equals(m.getName())) {
                    recipes = m.invoke(rm);
                    break;
                }
            }
            if (!(recipes instanceof java.util.Collection<?>)) {
                // 26.3 起 RecipeManager 没有 getRecipes() 了：配方放在 private final
                // RecipeMap recipes 里，必须走 RecipeMap#values()。旧实现到这一步就
                // 直接打印 "(getRecipes() unavailable)"，看起来像"配方没加载"，
                // 其实是假象 —— dual89 的 4646 条就是这么丢的。
                recipes = recipesFromRecipeMap(rm, loader);
            }
            if (!(recipes instanceof java.util.Collection<?> collection)) {
                log("RECIPE                 (recipe manager has no readable recipe collection)");
                return;
            }

            Map<String, Integer> byNs = new TreeMap<>();
            int total = 0;
            for (Object holder : collection) {
                total++;
                byNs.merge(namespaceOfHolder(holder), 1, Integer::sum);
            }

            List<String> modded = new ArrayList<>();
            for (var e : byNs.entrySet()) {
                if (!"minecraft".equals(e.getKey())) {
                    modded.add(e.getKey() + "=" + e.getValue());
                }
            }
            log(String.format("%-22s total=%-6d minecraft=%-6d modded: %s",
                    "RECIPE(recipe manager)", total, byNs.getOrDefault("minecraft", 0),
                    modded.isEmpty() ? "(none)" : String.join(", ", modded)));
        } catch (Throwable t) {
            log("RECIPE                 (dump failed: " + t + ")");
        }
    }

    /**
     * 26.3 的 {@code RecipeManager} 把配方收进了 {@code private final RecipeMap recipes}，
     * 公开 API 只剩 {@code getRecipeFor(...)} 这类按类型查的。这里读那个字段再调
     * {@code RecipeMap#values()}。
     */
    private static Object recipesFromRecipeMap(Object rm, ClassLoader loader) {
        try {
            Class<?> rmClass = Class.forName("net.minecraft.world.item.crafting.RecipeManager", false, loader);
            Class<?> mapClass = Class.forName("net.minecraft.world.item.crafting.RecipeMap", false, loader);
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(rmClass, mapClass);
            Field field = rmClass.getDeclaredField("recipes");
            field.setAccessible(true);
            Object map = field.get(rm);
            if (map == null) {
                return null;
            }
            Method values = mapClass.getMethod("values");
            return values.invoke(map);
        } catch (Throwable t) {
            log("RECIPE                 (RecipeMap fallback failed: " + t + ")");
            return null;
        }
    }

    /**
     * 创造模式标签页诊断。
     *
     * <p>用户在游戏里反馈"fabric 的 mod 在创造模式下没有单独的 tab"。
     * 注册表里明明有（{@code CREATIVE_MODE_TAB modded: techreborn=1}），
     * 所以问题不在注册，而在<b>可见性</b>：
     * <pre>
     *   CreativeModeTab.shouldDisplay() = (type != CATEGORY) || hasAnyItems()
     * </pre>
     * 也就是<b>空的 CATEGORY 标签页会被整个隐藏</b>。Fabric 的 mod 靠
     * {@code CreativeModeTabEvents.modifyOutputEvent(key)} 往 tab 里塞物品
     * （由 {@code fabric-creative-tab-api-v1} 的 {@code CreativeModeTabMixin}
     * 在 {@code buildContents} TAIL 触发）。这条链只要断一环，tab 就是空的、也就不显示。
     *
     * <p>这里把每个 tab 的 type / 物品数 / shouldDisplay 都打出来，
     * 一眼就能区分"没注册"、"注册了但没物品"、"有物品但被分页挤掉了"。
     */
    private static void dumpCreativeTabs(Object server, ClassLoader loader) {
        try {
            Class<?> bir = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false, loader);
            Class<?> tabsClass = Class.forName("net.minecraft.world.item.CreativeModeTabs", false, loader);
            Class<?> tabClass = Class.forName("net.minecraft.world.item.CreativeModeTab", false, loader);
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(bir, tabsClass, tabClass);

            Object registry = bir.getField("CREATIVE_MODE_TAB").get(null);
            // 客户端开创造界面前会先 tryRebuildTabContents(...)，服务端不一定会调。
            // 这里主动触发一次（hasPermissions=true，把 OP_BLOCKS 也算上），
            // 否则所有 tab 的 displayItems 都是空的，诊断就没有意义。
            forceRebuildTabContents(server, tabsClass, loader);

            // 注意：不要用 registry.get(Object) —— Registry 里没有这个重载
            // （只有 get(int) / get(ResourceKey) / get(Identifier)），
            // 直接走 stream() 拿实例最稳。
            java.util.stream.Stream<?> stream =
                    (java.util.stream.Stream<?>) registry.getClass().getMethod("stream").invoke(registry);
            List<Object> tabs = new ArrayList<>(stream.toList());
            Method getKey = methodByName(registry.getClass(), "getKey", 1);
            Method getType = tabClass.getMethod("getType");
            Method getDisplayItems = tabClass.getMethod("getDisplayItems");
            Method shouldDisplay = tabClass.getMethod("shouldDisplay");

            int visible = 0;
            log("---- creative tabs ----");
            for (Object tab : tabs) {
                Object key = getKey.invoke(registry, tab);
                Object type = getType.invoke(tab);
                int items = ((java.util.Collection<?>) getDisplayItems.invoke(tab)).size();
                boolean shown = (Boolean) shouldDisplay.invoke(tab);
                if (shown) {
                    visible++;
                }
                log(String.format("CREATIVE_TAB %-46s type=%-12s items=%-5d display=%s",
                        shortKey(key), type, items, shown ? "YES" : "NO(hidden)"));
            }
            log("CREATIVE_TAB summary: total=" + tabs.size() + " visible=" + visible);

            // 分页数据源：CreativeModeInventoryScreen 的 pages 是从这里切的。
            // 这个调用会走 ToolAgent 注入的桥（FabricCreativeTabBridge.complete），
            // 所以打出来的就是"修好之后"的列表 —— 里面出现 techreborn:item_group
            // 就证明分页会把它带上。
            Class<?> tabRegistry = Class.forName(
                    "net.neoforged.neoforge.common.CreativeModeTabRegistry", false, loader);
            try {
                Object sorted = tabRegistry.getMethod("getSortedCreativeModeTabs").invoke(null);
                if (sorted instanceof List<?> sortedList) {
                    StringBuilder sb = new StringBuilder();
                    for (Object tab : sortedList) {
                        sb.append(shortKey(getKey.invoke(registry, tab))).append(' ');
                    }
                    log("CREATIVE_TAB neoForge sorted order (" + sortedList.size() + "): "
                            + sb.toString().trim());
                    // 完全复刻 CreativeModeInventoryScreen.init() 的分页逻辑：
                    // getSortedCreativeModeTabs().filter(CreativeModeTab::hasAnyItems) 每 10 个一页。
                    // 构造出来的 page 会在构造器尾部被注入的
                    // CreativeTabPageDiag.onPage(...) 打出来，这就是"玩家看到的那一页"。
                    replayPageBuilding(tabClass, sortedList, loader);
                }
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                log("CREATIVE_TAB getSortedCreativeModeTabs threw: " + cause);
                StackTraceElement[] st = cause.getStackTrace();
                for (int i = 0; i < Math.min(4, st.length); i++) {
                    log("    at " + st[i]);
                }
            }
        } catch (Throwable t) {
            log("creative tab dump failed: " + t);
        }
    }

    /** 复刻 {@code CreativeModeInventoryScreen.init()} 的分页切法，让 page 诊断真的跑一遍。 */
    private static void replayPageBuilding(Class<?> tabClass, List<?> sorted, ClassLoader loader) {
        try {
            Class<?> pageClass = Class.forName(
                    "net.neoforged.neoforge.client.gui.CreativeTabsScreenPage", false, loader);
            java.lang.reflect.Constructor<?> ctor = pageClass.getConstructor(List.class);
            Method hasAnyItems = tabClass.getMethod("hasAnyItems");

            List<Object> filtered = new ArrayList<>();
            for (Object tab : sorted) {
                if ((Boolean) hasAnyItems.invoke(tab)) {
                    filtered.add(tab);
                }
            }
            log("CREATIVE_PAGE filtered=" + filtered.size() + " of " + sorted.size()
                    + " (filter = CreativeModeTab::hasAnyItems)");
            for (int i = 0; i < filtered.size(); i += 10) {
                int end = Math.min(i + 10, filtered.size());
                ctor.newInstance(new ArrayList<>(filtered.subList(i, end)));
            }
        } catch (Throwable t) {
            log("CREATIVE_PAGE replay failed: " + t);
        }
    }

    /** 按"名字 + 形参个数"找方法：泛型擦除后 {@code getKey(T)} 的签名不好硬编码。 */
    private static Method methodByName(Class<?> owner, String name, int arity) {
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                return m;
            }
        }
        throw new IllegalStateException("no method " + owner.getName() + "#" + name + "/" + arity);
    }

    /** 主动跑一次 {@code CreativeModeTabs.tryRebuildTabContents(features, true, registryAccess)}。 */
    private static void forceRebuildTabContents(Object server, Class<?> tabsClass, ClassLoader loader) {
        try {
            Object worldData = server.getClass().getMethod("getWorldData").invoke(server);
            Object features = worldData.getClass().getMethod("enabledFeatures").invoke(worldData);
            Object registryAccess = server.getClass().getMethod("registryAccess").invoke(server);
            for (Method m : tabsClass.getMethods()) {
                if (!"tryRebuildTabContents".equals(m.getName()) || m.getParameterCount() != 3) {
                    continue;
                }
                m.invoke(null, features, Boolean.TRUE, registryAccess);
                return;
            }
        } catch (Throwable t) {
            log("tryRebuildTabContents failed: " + t);
        }
    }

    /** {@code ResourceKey[minecraft:creative_mode_tab / techreborn:main]} → {@code techreborn:main}。 */
    private static String shortKey(Object key) {
        String s = String.valueOf(key);
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.trim();
        if (s.endsWith("]")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** {@code RecipeHolder#id()} → {@code ResourceKey#identifier()} → 命名空间。 */
    private static String namespaceOfHolder(Object holder) {
        try {
            Object key = holder.getClass().getMethod("id").invoke(holder);
            Object identifier = key.getClass().getMethod("identifier").invoke(key);
            Object ns = identifier.getClass().getMethod("getNamespace").invoke(identifier);
            return String.valueOf(ns);
        } catch (Throwable t) {
            return namespaceOf(holder);
        }
    }

    /**
     * 从 ResourceKey / Identifier / Map.Entry 里尽量取出命名空间。
     * 不同注册表返回的 key 类型不完全一致，这里全部按"toString 里找冒号前那段"处理。
     */
    private static String namespaceOf(Object key) {
        String s = String.valueOf(key);
        // ResourceKey[minecraft:block / minecraft:stone] 这种形式，取最后一个 "/" 之后
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.trim();
        if (s.endsWith("]")) {
            s = s.substring(0, s.length() - 1);
        }
        int colon = s.indexOf(':');
        if (colon > 0) {
            return s.substring(0, colon);
        }
        return "minecraft";
    }

    private static void log(String message) {
        org.slf4j.LoggerFactory.getLogger("MCLoader/Compat").info("[MCLoader/Compat] {}", message);
    }
}
