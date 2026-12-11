package dev.mcloader.compat.ffapi.modelloading;

import com.mojang.datafixers.util.Either;
import com.mojang.serialization.MapCodec;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.neoforged.neoforge.client.model.block.BlockStateModelHooks;
import net.neoforged.neoforge.client.model.block.CustomUnbakedBlockStateModel;

/**
 * 在 NeoForge 的 blockstate 单模型 codec 上挂一层 Fabric {@code fabric:type} 分支。
 *
 * <p>为什么用 {@code @Inject(at=RETURN, cancellable)} 而不是 MixinExtras 的
 * {@code @ModifyReturnValue}：工具 jar 的编译期依赖越少越好，而这里
 * "改返回值"就是一次 setReturnValue，语义上完全等价。
 *
 * <p>被 {@code BlockStateModel.Unbaked.SINGLE_MODEL_CODEC} 和
 * {@code WEIGHTED_MODEL_CODEC} 共享——两者都从 {@code makeSingleModelCodec()} 派生，
 * 所以挂在这一处就同时覆盖"单个模型"和"带 weight 的模型列表"。
 *
 * <p>对应 ForgifiedFabricAPI 的
 * {@code vendor/ffapi/fabric-model-loading-api-v1/.../mixin/client/model/loading/BlockStateModelHooksMixin.java}。
 */
@Mixin(BlockStateModelHooks.class)
public class BlockStateModelHooksMixin {

    @Inject(method = "makeSingleModelCodec", at = @At("RETURN"), cancellable = true)
    private static void mcloader$chainFabricCustomModels(
            CallbackInfoReturnable<MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>>> cir) {
        cir.setReturnValue(FabricBlockStateModelCodecBridge.wrap(cir.getReturnValue()));
    }
}
