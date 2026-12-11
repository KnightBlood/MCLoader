package dev.mcloader.compat.diag;

import java.lang.reflect.Field;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.neoforged.neoforge.model.data.ModelData;
import net.neoforged.neoforge.model.data.ModelDataManager;

/**
 * 诊断 NeoForge 的 {@code ModelData} 收集链路是否在 dual 下正常工作。
 *
 * <h2>为什么盯这里</h2>
 * AE2 的线缆几何由 {@code CableBusModel.collectParts} 生成，它的第一件事是：
 * <pre>
 *   var renderState = level.getModelData(pos).get(CableBusRenderState.PROPERTY);
 *   if (renderState == null) return;        // 一个 quad 都不加 → 线缆完全不可见
 * </pre>
 * 而 {@code getModelData} 依赖 {@code ModelDataManager}：
 * <ul>
 *   <li>{@code IBlockEntityExtension.onLoad()} 默认调 {@code requestModelDataUpdate()}
 *       → {@code requestRefresh(te)} 把位置塞进 {@code needModelDataRefresh}</li>
 *   <li>{@code refreshAt()} 取出这些位置、调 {@code BlockState#getModelData()}、填缓存</li>
 * </ul>
 * 任何一环断掉，{@code get(PROPERTY)} 都是 null，且**不产生任何日志**。
 *
 * <h2>探针输出怎么读</h2>
 * <ul>
 *   <li>{@code pending=0} 且 {@code cache=0} → {@code requestRefresh} 从未被调用，
 *       即 {@code onLoad()} 的默认实现没生效（接口默认方法在 dual 下丢了）</li>
 *   <li>{@code pending>0} 但 {@code cache=0} → refresh 排队了但没被消费</li>
 *   <li>{@code cache>0} → 管理器正常，问题在 AE2 的 {@code getModelData()} 或 PROPERTY 匹配</li>
 * </ul>
 *
 * <p>只在 {@code -Dmcloader.diag.modeldata=true} 时打印。
 */
@Mixin(ModelDataManager.class)
public class ModelDataManagerProbeMixin {

    private static final String PROPERTY = "mcloader.diag.modeldata";
    private static int logged;

    @Inject(method = "getAt(Lnet/minecraft/core/BlockPos;)Lnet/neoforged/neoforge/model/data/ModelData;",
            at = @At("RETURN"))
    private void mcloader$probeGetAt(
            net.minecraft.core.BlockPos pos,
            CallbackInfoReturnable<ModelData> cir) {
        if (!Boolean.getBoolean(PROPERTY) || logged >= 20) {
            return;
        }
        // 注意：**不能**在这里过滤掉 EMPTY。
        // 之前的版本写了 `if (empty) return;`，本意是避免刷屏，结果正好滤掉了
        // 我们要查的那种情况（bug 就是"数据永远为空"），探针跑了三轮全是 0 条。
        // 现在只限频，空和非空都打。
        logged++;
        ModelData data = cir.getReturnValue();
        int props = data == null ? -1 : data.getProperties().size();
        boolean isCable = false;
        if (data != null && props > 0) {
            for (var p : data.getProperties()) {
                String n = String.valueOf(p);
                if (n.contains("CableBus") || n.contains("cable")) {
                    isCable = true;
                    break;
                }
            }
        }
        int pending = countMap(this, "needModelDataRefresh");
        int cache = countMap(this, "modelDataCache");
        System.out.println("[MCLoader/ModelData] getAt(" + pos + ")"
                + " props=" + props
                + (isCable ? " ★CABLE" : "")
                + " pendingSections=" + pending
                + " cachedSections=" + cache
                + " owner=" + ownerThreadName(this));
    }

    /** {@code owningThread} 决定 refreshAt 会不会早退，必须打出来。 */
    private static String ownerThreadName(Object manager) {
        try {
            Field f = ModelDataManager.class.getDeclaredField("owningThread");
            f.setAccessible(true);
            Object t = f.get(manager);
            return t == null ? "null" : ((Thread) t).getName();
        } catch (Throwable e) {
            return "?";
        }
    }

    /** 反射读 private 的 Long2ObjectMap 字段大小（探针专用，失败返回 -1）。 */
    private static int countMap(Object target, String fieldName) {
        try {
            Field f = ModelDataManager.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object map = f.get(target);
            return map == null ? 0 : ((java.util.Map<?, ?>) map).size();
        } catch (Throwable t) {
            return -1;
        }
    }
}
