package dev.mcloader.compat.dual;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * 把 Fabric 直接注册进 {@code BuiltInRegistries.CREATIVE_MODE_TAB} 的标签页
 * 补进 NeoForge 的"排序后标签页列表"。
 *
 * <p>问题（dual94 诊断实测）：TechReborn 的 {@code techreborn:item_group} 标签页
 * <b>确实注册上了</b>，而且<b>有 752 个物品</b>、{@code shouldDisplay()=true}：
 * <pre>
 *   CREATIVE_TAB techreborn:item_group   type=CATEGORY  items=752  display=YES
 * </pre>
 * 但游戏里看不到。原因不在标签页本身，而在<b>分页数据源</b>：
 * {@code CreativeModeInventoryScreen} 的 {@code pages} 是从
 * {@code CreativeModeTabRegistry.getSortedCreativeModeTabs()} 切的，
 * 而 {@code SORTED_TABS} 是 NeoForge 在它自己的时机（{@code sortTabs()}）填的。
 * Fabric mod 绕过 {@code RegisterCreativeModeTabsEvent} 直接写注册表，
 * 于是它的标签页永远进不了 {@code SORTED_TABS}，分页里就没有它 ——
 * 页面数还是 2，但第 2 页只剩 hotbar / search 两个默认标签页。
 *
 * <p>修法（桥接，不是 DROP）：把
 * {@code getSortedCreativeModeTabs()} 的 {@code ARETURN} 换成
 * "先过一遍本类 {@code complete(...)}"。它保留 NeoForge 原有的顺序，
 * 只把"在注册表里、是 CATEGORY 类型、但列表里没有"的标签页按 id 追加到末尾。
 *
 * <p>为什么只补 {@code CATEGORY}：{@code hotbar} / {@code search} / {@code inventory}
 * 由 NeoForge 的 {@code DEFAULT_TABS} 单独处理，混进去会重复显示。
 *
 * <p>本类在 system classloader，看不到游戏类，全部反射。
 */
public final class FabricCreativeTabBridge {

    private FabricCreativeTabBridge() {
    }

    /**
     * @param sorted NeoForge 原样的排序列表（不可变视图）
     * @param loader 游戏层 classloader（由注入点用 {@code Class.getClassLoader()} 传进来）
     * @return 补齐后的列表；没有缺失时原样返回入参
     */
    public static List<?> complete(List<?> sorted, ClassLoader loader) {
        if (sorted == null) {
            return null;
        }
        try {
            Class<?> builtInRegistries =
                    Class.forName("net.minecraft.core.registries.BuiltInRegistries", false, loader);
            Class<?> tabClass = Class.forName("net.minecraft.world.item.CreativeModeTab", false, loader);
            Class<?> typeClass = Class.forName("net.minecraft.world.item.CreativeModeTab$Type", false, loader);

            Object category = null;
            for (Object constant : typeClass.getEnumConstants()) {
                if ("CATEGORY".equals(((Enum<?>) constant).name())) {
                    category = constant;
                }
            }
            if (category == null) {
                return sorted;
            }

            Object registry = builtInRegistries.getField("CREATIVE_MODE_TAB").get(null);
            Method stream = registry.getClass().getMethod("stream");
            Method getType = tabClass.getMethod("getType");
            Method getKey = methodByName(registry.getClass(), "getKey", 1);
            Method isAlignedRight = tabClass.getMethod("isAlignedRight");

            Set<Object> present = Collections.newSetFromMap(new IdentityHashMap<>());
            present.addAll(sorted);

            List<Object> missing = new ArrayList<>();
            for (Object tab : ((java.util.stream.Stream<?>) stream.invoke(registry)).toList()) {
                if (present.contains(tab)) {
                    continue;
                }
                if (getType.invoke(tab) != category) {
                    continue;
                }
                // NeoForge 的 sortTabs 只收左对齐的标签页（op_blocks / inventory 这类
                // 右对齐的由 DEFAULT_TABS 单独挂到每一页末尾）。这里必须同样排除，
                // 否则 op_blocks 会在分页行里重复出现（dual98 实测补进去过）。
                if ((Boolean) isAlignedRight.invoke(tab)) {
                    continue;
                }
                missing.add(tab);
            }
            if (missing.isEmpty()) {
                return sorted;
            }

            // 按注册 id 排序，保证同一批 mod 每次进游戏顺序一致
            missing.sort(Comparator.comparing(tab -> keyOf(registry, getKey, tab)));
            List<Object> out = new ArrayList<>(sorted);
            out.addAll(missing);

            StringBuilder names = new StringBuilder();
            for (Object tab : missing) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(keyOf(registry, getKey, tab));
            }
            log("creative tab order patched: +" + missing.size() + " [" + names + "]");
            return java.util.Collections.unmodifiableList(out);
        } catch (Throwable t) {
            log("creative tab order patch failed: " + t);
            return sorted;
        }
    }

    private static String keyOf(Object registry, Method getKey, Object tab) {
        try {
            return String.valueOf(getKey.invoke(registry, tab));
        } catch (Throwable t) {
            return String.valueOf(tab);
        }
    }

    private static Method methodByName(Class<?> owner, String name, int arity) {
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                return m;
            }
        }
        throw new IllegalStateException("no method " + owner.getName() + "#" + name + "/" + arity);
    }

    private static void log(String message) {
        org.slf4j.LoggerFactory.getLogger("MCLoader/Compat").info("[MCLoader/Compat] {}", message);
    }
}
