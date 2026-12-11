package dev.mcloader.compat.dual;

import java.lang.reflect.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric {@code CustomDamageHandler} 到 NeoForge {@code ItemStack#hurtAndBreak(int, ServerLevel, LivingEntity, Consumer)} 的桥。
 *
 * <h2>为什么需要</h2>
 * Fabric 的 {@code net.fabricmc.fabric.mixin.item.ItemStackMixin#hookDamage} 是 {@code @WrapOperation}，
 * 拦截 {@code ItemStack.hurtAndBreak(int, ServerLevel, ServerPlayer, Consumer)}，通过
 * {@code ItemStack#fabric_getCustomDamageHandler()} 获取 {@code CustomDamageHandler}，调用
 * {@code CustomDamageHandler.damage(ItemStack, int, LivingEntity, EquipmentSlot, Runnable) -> int}，
 * 让 mod 能自定义物品受损逻辑（返回实际应扣除的损伤量）。
 *
 * <p>NeoForge 26.3 把 {@code hurtAndBreak(int, LivingEntity, EquipmentSlot)} 改成调用
 * {@code hurtAndBreak(int, ServerLevel, LivingEntity, Consumer)} 重载，并在其中调用
 * {@code Item.damageItem(ItemStack, int, LivingEntity, Consumer) -> int}。Fabric 的 handler
 * 入参包含 {@code EquipmentSlot}，新调用点没有，签名无法用 {@code @At} 规则改写，只能 DROP ——
 * 但 DROP 会让 Fabric 的 {@code CustomDamageHandler} 彻底失效。
 *
 * <h2>做法</h2>
 * 用 agent 在 {@code ItemStack.hurtAndBreak(int, ServerLevel, LivingEntity, Consumer)} 的
 * {@code Item.damageItem} 调用之后、{@code processDurabilityChange} 调用之前，插入
 * {@code FabricDamageBridge.adjustDamage(stack, amount, entity, originalDamage)}。
 * 如果 Fabric handler 返回与原值不同的损伤量，以 Fabric 结果为准；否则保留 NeoForge 原生结果。
 * 两套判定叠加，不是二选一。
 *
 * <p>本类不直接引用任何 {@code net.minecraft.*} 类，所有 Minecraft/Fabric 类均在运行时
 * 通过 {@code Class.forName} 解析（与 {@link FabricEnchantmentBridge} 同一模式）。
 */
public final class FabricDamageBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final String ITEM_STACK_CLASS = "net.minecraft.world.item.ItemStack";
    private static final String CUSTOM_DAMAGE_HANDLER_CLASS =
            "net.fabricmc.fabric.api.item.v1.CustomDamageHandler";
    private static final String GET_HANDLER_METHOD = "fabric_getCustomDamageHandler";

    private static volatile Method getCustomDamageHandler;
    private static volatile Method damageMethod;
    private static volatile boolean unavailable;

    private FabricDamageBridge() {}

    /**
     * 由 agent 织入 {@code ItemStack.hurtAndBreak(int, ServerLevel, LivingEntity, Consumer)}
     * 的 {@code Item.damageItem} 调用之后：
     * <pre>
     *   int neo = Item.damageItem(this, amount, entity, consumer);
     *   int adjusted = FabricDamageBridge.adjustDamage(this, amount, entity, neo);
     *   // 后续 processDurabilityChange / applyDamage 使用 adjusted
     * </pre>
     *
     * @param stack         {@code ItemStack} 实例（this）
     * @param amount        原始损伤量参数
     * @param entity        {@code LivingEntity} 受伤实体
     * @param originalDamage {@code Item.damageItem} 返回的原始损伤量
     * @return Fabric handler 若返回不同值则以 Fabric 为准，否则保留原值
     */
    public static int adjustDamage(Object stack, int amount, Object entity, int originalDamage) {
        if (unavailable) {
            return originalDamage;
        }
        try {
            if (getCustomDamageHandler == null || damageMethod == null) {
                resolve();
            }
            if (getCustomDamageHandler == null || damageMethod == null) {
                return originalDamage;
            }
            Object handler = getCustomDamageHandler.invoke(stack);
            if (handler == null) {
                return originalDamage;
            }
            damageMethod.setAccessible(true);
            Object result = damageMethod.invoke(handler, stack, amount, entity, null, null);
            if (result instanceof Integer) {
                int customDamage = (Integer) result;
                if (customDamage != originalDamage) {
                    return customDamage;
                }
            }
            return originalDamage;
        } catch (Exception e) {
            unavailable = true;
            LOGGER.warn("Fabric CustomDamageHandler bridge disabled after failure", e);
            return originalDamage;
        }
    }

    private static void resolve() throws Exception {
        ClassLoader tcl = Thread.currentThread().getContextClassLoader();

        // 查找 ItemStack 的 fabric_getCustomDamageHandler() 方法
        Class<?> itemStackClass = Class.forName(ITEM_STACK_CLASS, true, tcl);
        Class<?> handlerClass = Class.forName(CUSTOM_DAMAGE_HANDLER_CLASS, true, tcl);

        for (Method m : itemStackClass.getMethods()) {
            if (!m.getName().equals(GET_HANDLER_METHOD)) {
                continue;
            }
            if (m.getParameterCount() != 0) {
                continue;
            }
            if (!handlerClass.isAssignableFrom(m.getReturnType())) {
                continue;
            }
            getCustomDamageHandler = m;
            break;
        }

        // 查找 CustomDamageHandler.damage(ItemStack, int, LivingEntity, EquipmentSlot, Runnable) -> int
        for (Method m : handlerClass.getMethods()) {
            if (!m.getName().equals("damage")) {
                continue;
            }
            if (m.getParameterCount() != 5) {
                continue;
            }
            if (m.getReturnType() != int.class) {
                continue;
            }
            damageMethod = m;
            break;
        }

        if (getCustomDamageHandler == null || damageMethod == null) {
            unavailable = true;
            LOGGER.warn("Fabric CustomDamageHandler not found; damage bridge disabled");
        }
    }

    /** 诊断。 */
    public static String describe() {
        return "CustomDamageHandler bridge: " + (unavailable ? "disabled" : "active");
    }
}
