package dev.mcloader.compat.diag;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 抓 {@code CableBusModel$Unbaked.bake} 的返回值。
 *
 * <p>为什么要单独一个类：{@code bake} 在**内部类** {@code CableBusModel$Unbaked} 上，
 * 不在 {@code CableBusModel} 上。最初把这条探针写在 {@code @Mixin(CableBusModel)} 里、
 * method 写 "bake"，注入点根本不存在，加上 {@code require = 0} 就静默跳过了，
 * 导致探针跑了三轮一条输出都没有。
 *
 * <p>这条探针的价值：bake 发生在**模型烘焙阶段**，不需要玩家走到线缆旁边。
 * <ul>
 *   <li>返回 {@code CableBusModel} → 几何交给 {@code collectParts}，由 {@code CableBuilder} 生成</li>
 *   <li>返回 {@code SimpleModelWrapper} 之类 → 走固定方块模型，线缆外观必然不对</li>
 * </ul>
 *
 * <p>只在 {@code -Dmcloader.diag.cable=true} 时打印。
 */
@Mixin(targets = "appeng.client.render.cablebus.CableBusModel$Unbaked")
public class CableBusUnbakedBakeProbeMixin {

    private static final String PROPERTY = "mcloader.diag.cable";
    private static int logged;

    @Inject(method = "bake", at = @At("RETURN"))
    private void mcloader$probeBake(
            net.minecraft.client.resources.model.ModelBaker baker,
            CallbackInfoReturnable<Object> cir) {
        if (!Boolean.getBoolean(PROPERTY) || logged >= 6) {
            return;
        }
        logged++;
        Object model = cir.getReturnValue();
        String cls = model == null ? "NULL" : model.getClass().getName();
        StringBuilder extra = new StringBuilder();
        if (model != null) {
            // DynamicBlockStateModel 才有的两个方法；反射取，避免编译期依赖 AE2
            try {
                var m = model.getClass().getMethod("materialFlags");
                extra.append(" flags=").append(m.invoke(model));
            } catch (Throwable ignored) {
            }
            try {
                var m = model.getClass().getMethod("particleMaterial");
                Object pm = m.invoke(model);
                extra.append(" particle=").append(pm == null ? "NULL" : pm);
            } catch (Throwable ignored) {
            }
        }
        System.out.println("[MCLoader/CableBake] CableBusModel$Unbaked.bake -> " + cls + extra);
    }
}
