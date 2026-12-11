package dev.mcloader.compat.dual;

/**
 * 桥接 Fabric 的流体-船交互语义到 NeoForge 的
 * {@code AbstractBoat#canBoatInFluid(FluidState)}。
 *
 * Fabric 的 {@code AbstractBoatMixin#customFluidSupport} 原为 {@code @WrapOperation}，
 * 拦截 {@code FluidState.is(TagKey)}，检查是否为水或自定义流体的
 * {@code FluidBehavior#canSupportBoat()}。NeoForge 把所有
 * {@code fluidState.is(FluidTags.WATER)} 换成了
 * {@code this.canBoatInFluid(fluidState)}，并新增
 * {@code IAbstractBoatExtension#canBoatInFluid(FluidState)} 作为扩展点。
 * Fabric 的 handler 签名 {@code (FluidState, TagKey, Operation)} 无法映射，只能 DROP。
 *
 * 桥接手法：在 {@code AbstractBoat} 两处 {@code invokevirtual canBoatInFluid}
 * 调用之后插入
 * {@code FabricBoatBridge.modifyCanBoat(boolean, AbstractBoat) -> boolean}。
 * 若 NeoForge 已返回 {@code true}，直接保留；若返回 {@code false}，则通过
 * {@code AbstractBoat} 重新查询当前位置的流体状态，检查 Fabric 的
 * {@code EntityFluidInteractionRegistry} 中的 {@code FluidBehavior#canSupportBoat()}。
 * 若 Fabric 返回 {@code true}，覆盖 NeoForge 的 {@code false}。
 *
 * 与 NeoForge 原生的 {@code IAbstractBoatExtension} 机制并行，不是二选一。
 *
 * <p>实现模式与 {@link FabricEnchantmentBridge} 一致：方法签名用
 * {@link Object} 参数，所有 Minecraft/Fabric 类在运行时通过
 * {@code Class.forName} 解析，构建时不依赖 {@code net.minecraft.*}；
 * Fabric API 不可用时优雅降级，返回原 {@code canBoatInFluid} 结果。
 */
public final class FabricBoatBridge {

    private FabricBoatBridge() {}

    /**
     * 修正 {@code canBoatInFluid} 的结果。
     *
     * @param original NeoForge 原生的 {@code canBoatInFluid} 结果
     * @param boat {@code AbstractBoat} 实例
     * @return {@code true} 表示船可以在该流体中漂浮；{@code false} 表示不能
     */
    @SuppressWarnings("unchecked")
    public static boolean modifyCanBoat(boolean original, Object boat) {
        if (original) {
            return true;
        }
        try {
            // 通过 AbstractBoat 重新获取当前位置的流体状态
            Class<?> boatClazz = Class.forName("net.minecraft.world.entity.vehicle.boat.AbstractBoat");
            var levelMethod = boatClazz.getMethod("level");
            var posMethod = boatClazz.getMethod("blockPosition");
            Object level = levelMethod.invoke(boat);
            Object blockPos = posMethod.invoke(boat);
            var belowMethod = Class.forName("net.minecraft.core.BlockPos").getMethod("below");
            Object belowPos = belowMethod.invoke(blockPos);
            var getFluidState = Class.forName("net.minecraft.world.level.Level").getMethod("getFluidState", Class.forName("net.minecraft.core.BlockPos"));
            Object fluidState = getFluidState.invoke(level, belowPos);

            // 检查 Fabric 的 EntityFluidInteractionRegistry
            Class<?> registryClazz = Class.forName("net.fabricmc.fabric.impl.content.registry.fluid.EntityFluidInteractionRegistryImpl");
            var getMethod = registryClazz.getMethod("get", Object.class);
            Object registry = getMethod.invoke(null);
            var fluidBehaviorMethod = registry.getClass().getMethod("getFluidBehavior", Object.class);
            Object fluidBehavior = fluidBehaviorMethod.invoke(registry, fluidState);
            if (fluidBehavior == null) {
                return false;
            }
            var canSupportBoat = fluidBehavior.getClass().getMethod("canSupportBoat");
            return (boolean) canSupportBoat.invoke(fluidBehavior);
        } catch (ClassNotFoundException e) {
            return original;
        } catch (Throwable t) {
            return original;
        }
    }
}
