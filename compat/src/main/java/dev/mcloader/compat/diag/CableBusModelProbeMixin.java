package dev.mcloader.compat.diag;

import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.SimpleModelWrapper;

/**
 * 诊断 AE2 线缆「几何在、贴图不可见」。
 *
 * <p>背景：AE2 的 {@code CableBusModel.createCableModel} 用 {@code CableBuilder} 代码生成
 * quad，再包成 {@code SimpleModelWrapper(quads, useAO, particleMaterial)}。
 * 如果 quad 为空，它会返回 {@code emptyCableModel}（几何直接消失）；
 * 如果 quad 非空但贴图采样不到，就是材质/sprite 的问题。
 *
 * <p>这个 mixin 只在 {@code -Dmcloader.diag.cable=true} 时打印，不改变任何行为。
 * 目标类是 AE2 的私有方法，所以用反射拿 {@code quads()} 与 {@code materialFlags()}，
 * 避免直接引 AE2 的类（工具 jar 不该依赖某个 mod）。
 */
@Mixin(targets = "appeng.client.render.cablebus.CableBusModel")
public class CableBusModelProbeMixin {

    private static final String PROPERTY = "mcloader.diag.cable";
    private static int logged;
    private static int collectLogged;

    /**
     * 注意：{@code bake} 不在 {@code CableBusModel} 上，而在内部类
     * {@code CableBusModel$Unbaked} 上。这里**不能**用 method="bake"，否则注入点不存在，
     * {@code require = 0} 会静默跳过（探针三轮全 0 条就是这个原因）。
     * 烘焙探针见 {@link CableBusUnbakedBakeProbeMixin}。
     */

    /**
     * 每帧渲染线缆都会走这里，比 {@code createCableModel} 可靠得多
     * （后者命中 {@code LoadingCache} 后就不再调用）。
     *
     * <p>{@code collectParts} 的签名：{@code (BlockAndTintGetter, BlockPos, BlockState,
     * RandomSource, List<BlockStateModelPart>)}。注入到 RETURN 时第 5 个参数已经填好，
     * 直接看它拿到了几个 part、每个 part 有多少 quad。
     */
    /**
     * 在 HEAD 就打印，因为 {@code collectParts} 里有个**提前 return**：
     *
     * <pre>
     *   var data = level.getModelData(pos).get(CableBusRenderState.PROPERTY);
     *   if (data == null) return;        // &lt;-- 字节码第 22-27 行
     * </pre>
     *
     * 拿到 null 就直接返回，一个 part 都不加 → 线缆完全不可见，
     * 表现正是「模型在、贴图看不到」。
     */
    @Inject(
            method = "collectParts(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
                    + "Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/util/RandomSource;"
                    + "Ljava/util/List;)V",
            at = @At("HEAD"))
    private void mcloader$probeCollectPartsHead(
            net.minecraft.client.renderer.block.BlockAndTintGetter level,
            net.minecraft.core.BlockPos pos,
            net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.util.RandomSource random,
            java.util.List<BlockStateModelPart> out,
            CallbackInfo ci) {
        if (!Boolean.getBoolean(PROPERTY) || collectLogged >= 12) {
            return;
        }
        // air 也要打：DynamicBlockStateModel 的默认 collectParts(random, parts)
        // 会转发成 collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO, air, ...)。
        // 收到 air/pos=0,0,0 恰恰说明渲染器走了那条**不带世界信息**的默认路径——
        // 而 EMPTY 上 getModelData 必然返回空，renderState 为 null，几何全丢。
        // 之前把 air 过滤掉，正好把这条最关键的证据滤没了。
        collectLogged++;
        Object renderState = null;
        String err = "";
        try {
            var modelData = level.getModelData(pos);
            var prop = Class.forName("appeng.block.networking.CableBusRenderState")
                    .getField("PROPERTY").get(null);
            renderState = modelData.get((net.neoforged.neoforge.model.data.ModelProperty<?>) prop);
        } catch (Throwable t) {
            err = " <" + t.getClass().getSimpleName() + ":" + t.getMessage() + ">";
        }
        System.out.println("[MCLoader/Cable] HEAD pos=" + pos
                + " state=" + state
                + " level=" + (level == null ? "null" : level.getClass().getSimpleName())
                + " renderState=" + (renderState == null ? "NULL" : renderState.getClass().getSimpleName())
                + err);
        // 前两条附上调用栈：用来确认渲染器到底走的是哪条 collectParts 路径
        if (collectLogged <= 2) {
            var trace = Thread.currentThread().getStackTrace();
            for (int i = 1; i < Math.min(trace.length, 12); i++) {
                System.out.println("[MCLoader/Cable]   at " + trace[i]);
            }
        }
    }

    @Inject(
            method = "collectParts(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
                    + "Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/util/RandomSource;"
                    + "Ljava/util/List;)V",
            at = @At("RETURN"))
    private void mcloader$probeCollectParts(
            net.minecraft.client.renderer.block.BlockAndTintGetter level,
            net.minecraft.core.BlockPos pos,
            net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.util.RandomSource random,
            java.util.List<BlockStateModelPart> out,
            CallbackInfo ci) {
        if (!Boolean.getBoolean(PROPERTY) || collectLogged >= 30) {
            return;
        }
        // 只关心真的有线缆的方块：air 是缓存预热/邻居查询，没有意义，
        // 而且会瞬间把 quota 用光（实测前 3 次全是 air）。
        boolean isAir = state == null || state.isAir();
        if (isAir) {
            return;
        }
        collectLogged++;
        int parts = out == null ? -1 : out.size();
        StringBuilder detail = new StringBuilder();
        if (out != null) {
            for (var part : out) {
                int quads = 0;
                for (var dir : net.minecraft.core.Direction.values()) {
                    var list = part.getQuads(dir);
                    quads += list == null ? 0 : list.size();
                }
                // 无朝向的 quad（null key）也要算
                var nullQuads = part.getQuads(null);
                quads += nullQuads == null ? 0 : nullQuads.size();
                detail.append(" [").append(part.getClass().getSimpleName())
                        .append(" quads=").append(quads)
                        .append(" flags=").append(part.materialFlags()).append(']');
            }
        }
        System.out.println("[MCLoader/Cable] collectParts pos=" + pos
                + " state=" + state
                + " parts=" + parts + detail);
    }

    @Inject(method = "createCableModel", at = @At("RETURN"))
    private void mcloader$probeCableModel(CallbackInfoReturnable<SimpleModelWrapper> cir) {
        if (!Boolean.getBoolean(PROPERTY) || logged >= 5) {
            return;
        }
        var wrapped = cir.getReturnValue();
        if (wrapped == null) {
            System.out.println("[MCLoader/Cable] createCableModel returned null");
            logged++;
            return;
        }
        logged++;
        try {
            int quadCount = -1;
            try {
                Method quads = SimpleModelWrapper.class.getMethod("quads");
                Object collection = quads.invoke(wrapped);
                Method getAll = collection.getClass().getMethod("getAll");
                quadCount = ((java.util.List<?>) getAll.invoke(collection)).size();
            } catch (ReflectiveOperationException ignored) {
            }
            Object particle = wrapped.particleMaterial();
            String sprite = "<null>";
            if (particle != null) {
                try {
                    Method m = particle.getClass().getMethod("sprite");
                    Object s = m.invoke(particle);
                    sprite = s == null ? "<null-sprite>" : s.toString();
                } catch (ReflectiveOperationException e) {
                    sprite = "<reflect-fail:" + e.getClass().getSimpleName() + ">";
                }
            }
            System.out.println("[MCLoader/Cable] wrapper=" + wrapped.getClass().getSimpleName()
                    + " quads=" + quadCount
                    + " materialFlags=" + wrapped.materialFlags()
                    + " ao=" + wrapped.useAmbientOcclusion()
                    + " particleSprite=" + sprite);
        } catch (RuntimeException e) {
            System.out.println("[MCLoader/Cable] probe failed: " + e);
        }
    }
}
