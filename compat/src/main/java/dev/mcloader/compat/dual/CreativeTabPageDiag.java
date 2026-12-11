package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 客户端诊断：把 NeoForge 分页对象里<b>真实</b>的标签页列表打出来。
 *
 * <p>为什么需要它：服务端那份诊断只能证明"注册表里有、有物品、在排序列表里"，
 * 但玩家看到的页面是 {@code CreativeModeInventoryScreen.init()} 用
 * {@code getSortedCreativeModeTabs().filter(CreativeModeTab::hasAnyItems)}
 * 每 10 个一组切出来的 {@code CreativeTabsScreenPage}。只有把这个对象里的
 * {@code tabs} 打出来，才能确认"到底进没进分页"。
 *
 * <p>注入点：{@code CreativeTabsScreenPage.<init>} 的 {@code RETURN} 之前，
 * 插 {@code ALOAD 0; INVOKESTATIC onPage(Object)V} —— 空栈入空栈出，
 * 不增删跳转，frame 完全不用重算。
 */
public final class CreativeTabPageDiag {

    private CreativeTabPageDiag() {
    }

    /** @param page {@code net.neoforged.neoforge.client.gui.CreativeTabsScreenPage} 实例 */
    public static void onPage(Object page) {
        if (page == null) {
            return;
        }
        try {
            ClassLoader loader = page.getClass().getClassLoader();
            Class<?> pageClass = page.getClass();
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(pageClass);

            Field tabsField = pageClass.getDeclaredField("tabs");
            tabsField.setAccessible(true);
            Object tabsObj = tabsField.get(page);
            if (!(tabsObj instanceof List<?> tabs)) {
                log("CREATIVE_PAGE tabs field is not a List");
                return;
            }

            Class<?> bir = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false, loader);
            Object registry = bir.getField("CREATIVE_MODE_TAB").get(null);
            Method getKey = methodByName(registry.getClass(), "getKey", 1);

            StringBuilder sb = new StringBuilder();
            for (Object tab : tabs) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(String.valueOf(getKey.invoke(registry, tab)));
            }
            log("CREATIVE_PAGE size=" + tabs.size() + " tabs=[" + sb + "]");
        } catch (Throwable t) {
            log("CREATIVE_PAGE dump failed: " + t);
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
