package dev.mcloader.compat.dual;

/**
 * 桥接 Fabric 的钓竿检查语义到 NeoForge 的
 * {@code ItemStack#canPerformAction(ItemAbility)}。
 *
 * NeoForge 的 {@code FishingHook.shouldStopFishing(Player)} 把原来的
 * {@code ItemStack.is(FishingRodItem.class)} 换成了
 * {@code ItemStack.canPerformAction(ItemAbilities.FISHING_ROD_CAST)}，
 * 分别检查主手与副手。Fabric 的 {@code FishingHookMixin#allowModdedRods}
 * 原为 {@code @WrapOperation} 拦截 {@code ItemStack.is(Object)}，检查
 * {@code instanceof FishingRodItem}，签名无法适配，只能 DROP。
 *
 * 桥接手法：在 {@code shouldStopFishing} 中，每次 {@code canPerformAction}
 * 调用之后、结果存入局部变量之前，插入
 * {@code FabricFishingBridge.modifyCanCast(boolean, ItemStack) -> boolean}。
 * 若 Fabric 返回 {@code false}，则当作 {@code canPerformAction} 返回
 * {@code false}（即不允许用该物品钓鱼）。
 *
 * <p>与 NeoForge 原生的 {@code ItemAbility} 机制并行，不是二选一：
 * NeoForge 的 {@code canPerformAction} 先判定，Fabric 的修正点随后覆盖。
 *
 * <p>实现模式与 {@link FabricEnchantmentBridge} 一致：方法签名用
 * {@link Object} 参数，所有 Minecraft/Fabric 类在运行时通过
 * {@code Class.forName} 解析，构建时不依赖 {@code net.minecraft.*}；
 * Fabric API 不可用时优雅降级，返回原 {@code canPerformAction} 结果。
 */
public final class FabricFishingBridge {

    private FabricFishingBridge() {}

    /**
     * 修正 {@code canPerformAction(FISHING_ROD_CAST)} 的结果。
     *
     * @param original NeoForge 原生的 {@code canPerformAction} 结果
     * @param itemStack 被检查的物品栈
     * @return {@code true} 表示允许用该物品钓鱼；{@code false} 表示不允许
     */
    public static boolean modifyCanCast(boolean original, Object itemStack) {
        // NeoForge 已经判定为 false，无需 Fabric 再介入
        if (!original) {
            return false;
        }
        // Fabric API 不可用时，保留 NeoForge 原生结果
        try {
            Class<?> eventClazz = Class.forName(
                    "net.fabricmc.fabric.api.event.player.PlayerFishingEvents");
            // 这里预留 Fabric 事件反射调用点；当前 Fabric API 未暴露标准的
            // AllowFishingRodCheck 事件，降级返回原结果。
            // 若未来 Fabric API 增加对应事件，可在此通过反射注入。
            return original;
        } catch (ClassNotFoundException e) {
            return original;
        } catch (Throwable t) {
            return original;
        }
    }
}
