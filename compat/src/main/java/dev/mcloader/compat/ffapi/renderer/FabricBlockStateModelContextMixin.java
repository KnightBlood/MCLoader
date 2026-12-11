package dev.mcloader.compat.ffapi.renderer;

import java.util.List;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 修 Fabric Indigo 渲染器丢世界上下文的问题 —— **AE2 线缆不可见的真正原因**。
 *
 * <h2>问题</h2>
 * {@code FabricBlockStateModel.emitQuads(emitter, level, pos, state, random, cullTest)}
 * 的参数里有 level / pos / state，但方法体第 102 行只写了：
 * <pre>
 *   ((BlockStateModel) this).collectParts(random, parts);   // 只传 random！
 * </pre>
 * 而 NeoForge 26.3 引入了带世界上下文的 6 参重载，{@code DynamicBlockStateModel} 把
 * 3 参版本实现成"用空世界转发"：
 * <pre>
 *   default void collectParts(RandomSource random, List&lt;...&gt; parts) {
 *       collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO,
 *                    Blocks.AIR.defaultBlockState(), random, parts);
 *   }
 * </pre>
 *
 * <h2>后果</h2>
 * AE2 的 {@code CableBusModel.collectParts} 第一句就是：
 * <pre>
 *   var renderState = level.getModelData(pos).get(CableBusRenderState.PROPERTY);
 *   if (renderState == null) return;      // 一个几何都不生成
 * </pre>
 * 拿到 {@code BlockAndTintGetter.EMPTY} 时 {@code getModelData} 必然返回空 →
 * {@code renderState == null} → 直接 return。**线缆在画面上完全消失，且不产生任何日志。**
 *
 * <h2>调用链（实测抓到的栈）</h2>
 * <pre>
 *   CableBusModel.collectParts
 *     ← DynamicBlockStateModel.collectParts(DynamicBlockStateModel.java:26)   ← 3 参转发
 *     ← FabricBlockStateModel.emitQuads(FabricBlockStateModel.java:102)       ← 丢上下文
 *     ← AltModelBlockRendererImpl.tesselateBlock
 *     ← SectionCompiler.redirect$znh000$fabric-renderer-api-v1$tesselateBlockProxy
 * </pre>
 * 也就是说：区块编译被 fabric-renderer-api 的 {@code @Redirect} 换成了 Indigo 的
 * {@code AltModelBlockRendererImpl}，于是绕开了原版 {@code ModelBlockRenderer.tesselateBlock}
 * —— 后者是正确调用 6 参版本的（字节码已验证）。
 *
 * <p>这也解释了为什么**纯 NeoForge 下线缆正常**：没有 Indigo 接管，走原版路径。
 *
 * <h2>修法</h2>
 * 用 {@code @WrapOperation} 精确替换第 102 行那一处调用，把它换成 6 参版本。
 * 不改 fabric 的类本身，也不影响其它调用点。
 */
@Mixin(targets = "net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModel")
public interface FabricBlockStateModelContextMixin {

    /**
     * 替换 {@code emitQuads} 里的 {@code collectParts(random, parts)}。
     *
     * <p>{@code emitQuads} 是接口的 default 方法，所以这里用 interface mixin，
     * handler 也必须是 default 方法（不能是 static）。
     * {@code @WrapOperation} 能拿到原调用的参数，{@code @Local(argsOnly = true)}
     * 则从 {@code emitQuads} 的参数表里取出 level / pos / state。
     */
    @WrapOperation(
            method = "emitQuads",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;"
                            + "collectParts(Lnet/minecraft/util/RandomSource;Ljava/util/List;)V"))
    default void mcloader$passWorldContext(
            BlockStateModel model,
            RandomSource random,
            List<BlockStateModelPart> parts,
            Operation<Void> original,
            @Local(argsOnly = true) BlockAndTintGetter level,
            @Local(argsOnly = true) BlockPos pos,
            @Local(argsOnly = true) BlockState state) {
        // 有世界上下文就走 6 参重载；DynamicBlockStateModel 实现的就是这个，
        // 于是 AE2 能拿到 CableBusRenderState。
        model.collectParts(level, pos, state, random, parts);
    }
}
