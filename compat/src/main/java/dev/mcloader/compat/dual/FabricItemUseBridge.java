package dev.mcloader.compat.dual;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric {@code ItemEvents.UseOnCallback} 到 NeoForge {@code Item#useOn(ItemStack, UseOnContext)} 的桥。
 *
 * <h2>为什么需要</h2>
 * Fabric 的 {@code net.fabricmc.fabric.mixin.event.interaction.ItemStackMixin#handleUseOnEvent}
 * 是 {@code @WrapOperation}，拦截 {@code ItemStack.useOn(UseOnContext)}，用它发
 * {@code ItemEvents.UseOnCallback}，让 mod 能拦截或修改"物品对方块使用"的结果。
 *
 * <p>NeoForge 26.3 把 {@code usedItem.useOn(context)} 换成了 {@code callback.apply(context)}
 *（{@code callback = getItem()::useOn}），并在 {@code Item.useOn} 内部先发
 * {@code UseItemOnBlockEvent}。Fabric 的 handler 入参是 {@code (Item, UseOnContext)}，
 * 新调用点是 {@code (Function, Object)}，签名无法用 {@code @At} 规则改写，只能 DROP ——
 * 但 DROP 会让 Fabric 的 {@code UseOnCallback} 彻底失效。
 *
 * <h2>做法</h2>
 * 用 agent 在 {@code Item.useOn(ItemStack, UseOnContext)} 的每个 {@code ARETURN} 前插入
 * {@code FabricItemUseBridge.onUseOn(item, stack, context, original)}。
 * 如果 Fabric 回调返回非 {@code InteractionResult#PASS} 的结果，以 Fabric 结果为准；
 * 否则保留 NeoForge 原生结果。两套判定叠加，不是二选一。
 *
 * <p>本类不直接引用任何 {@code net.minecraft.*} 类，避免构建时类路径缺失；
 * 所有 Minecraft/Fabric 类均在运行时通过 {@code Class.forName} 解析（与
 * {@link FabricEnchantmentBridge} 同一模式）。
 */
public final class FabricItemUseBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final String EVENTS_CLASS = "net.fabricmc.fabric.api.event.player.ItemEvents";
    private static final String USE_ON_CALLBACK_DOTTED =
            "net.fabricmc.fabric.api.event.player.ItemEvents$UseOnCallback";

    private static volatile Object invoker;
    private static volatile Method useOnMethod;
    private static volatile boolean unavailable;

    private FabricItemUseBridge() {}

    /**
     * 由 agent 织入 {@code Item.useOn(ItemStack, UseOnContext)} 的返回处：
     * <pre>
     *   Object neo = <原始返回值>;
     *   return FabricItemUseBridge.onUseOn(this, stack, context, neo);
     * </pre>
     *
     * @param item    {@code Item} 实例（this）
     * @param stack   {@code ItemStack}
     * @param context {@code UseOnContext}
     * @param original NeoForge 原生判定结果（InteractionResult 实例）
     * @return Fabric 回调若非 PASS 则以 Fabric 为准，否则保留原结果
     */
    public static Object onUseOn(Object item, Object stack, Object context, Object original) {
        if (unavailable) {
            return original;
        }
        try {
            if (useOnMethod == null || invoker == null) {
                resolve();
            }
            if (useOnMethod == null || invoker == null) {
                return original;
            }
            useOnMethod.setAccessible(true);
            Object result = useOnMethod.invoke(invoker, context);
            if (result != null && !isPass(result)) {
                return result;
            }
            return original;
        } catch (Exception e) {
            unavailable = true;
            LOGGER.warn("Fabric ItemEvents.UseOnCallback bridge disabled after failure", e);
            return original;
        }
    }

    private static boolean isPass(Object result) throws Exception {
        Class<?> passEnum = result.getClass().getEnumConstants() == null ? null
                : result.getClass();
        if (passEnum == null) {
            return false;
        }
        Object[] constants = passEnum.getEnumConstants();
        if (constants == null) {
            return false;
        }
        for (Object c : constants) {
            if ("PASS".equals(c.toString()) && c == result) {
                return true;
            }
        }
        return false;
    }

    private static void resolve() throws Exception {
        ClassLoader tcl = Thread.currentThread().getContextClassLoader();
        Class<?> eventsClass = Class.forName(EVENTS_CLASS, true, tcl);

        // 查找类型为 Event<ItemEvents.UseOnCallback> 的静态字段
        for (java.lang.reflect.Field field : eventsClass.getFields()) {
            if (!field.getType().getSimpleName().equals("Event")) {
                continue;
            }
            Type genericType = field.getGenericType();
            if (!(genericType instanceof ParameterizedType pt)) {
                continue;
            }
            Type[] args = pt.getActualTypeArguments();
            if (args.length == 0) {
                continue;
            }
            String typeName = args[0].getTypeName();
            if (!typeName.contains(USE_ON_CALLBACK_DOTTED)) {
                continue;
            }

            Object event = field.get(null);
            if (event == null) {
                continue;
            }
            Object dispatcher = event.getClass().getMethod("invoker").invoke(event);
            invoker = dispatcher;

            // 在分发器上找 useOn(UseOnContext) -> InteractionResult 方法
            for (Method m : dispatcher.getClass().getMethods()) {
                if (!m.getName().equals("useOn")) {
                    continue;
                }
                if (m.getParameterCount() != 1) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                if (!params[0].getSimpleName().equals("UseOnContext")) {
                    continue;
                }
                // 返回类型名包含 InteractionResult
                String retName = m.getReturnType().getSimpleName();
                if (!"InteractionResult".equals(retName)) {
                    continue;
                }
                useOnMethod = m;
                break;
            }
            break;
        }

        if (invoker == null || useOnMethod == null) {
            unavailable = true;
            LOGGER.warn("Fabric ItemEvents.UseOnCallback not found; item-use bridge disabled");
        }
    }

    /** 诊断。 */
    public static String describe() {
        return "ItemUseOn bridge: " + (unavailable ? "disabled" : "active");
    }
}
