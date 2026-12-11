package dev.mcloader.compat.diag;

import java.lang.reflect.Method;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelDispatcher;

/**
 * 诊断 AE2 {@code cable_bus} 的 blockstate 在 dual 下解析成了什么。
 *
 * <p>背景：{@code assets/ae2/blockstates/cable_bus.json} 只有一个 variant
 * {@code {"type": "ae2:cable_bus"}}，走 NeoForge 的
 * {@code NeoForgeExtraCodecs.dispatchMapOrElse("type", BLOCK_STATE_MODEL_IDS, ...)}。
 * dispatch 失败时会**回退**到 {@code SingleVariant.Unbaked.MAP_CODEC}，那个 codec 要
 * {@code model} 字段——没有就报错。但 26.3 的 blockstate 加载错误不写进日志，
 * 所以"日志干净"不等于"解析成功"。这个探针直接看解析产物的实际类型。
 *
 * <p>只在 {@code -Dmcloader.diag.blockstate=true} 时打印。
 */
@Mixin(BlockStateModelDispatcher.SimpleModelSelectors.class)
public class BlockStateModelDispatcherProbeMixin {

    private static final String PROPERTY = "mcloader.diag.blockstate";
    private static int logged;

    @Inject(method = "instantiate", at = @At("HEAD"))
    private void mcloader$probeSelectors(CallbackInfo ci) {
        if (!Boolean.getBoolean(PROPERTY) || logged >= 1) {
            return;
        }
        logged++;
        try {
            Method models = BlockStateModelDispatcher.SimpleModelSelectors.class.getMethod("models");
            @SuppressWarnings("unchecked")
            var map = (Map<String, BlockStateModel.Unbaked>) models.invoke(this);
            System.out.println("[MCLoader/BlockState] SimpleModelSelectors has " + map.size() + " variant(s)");
            int shown = 0;
            for (var e : map.entrySet()) {
                if (shown++ >= 8) {
                    break;
                }
                var value = e.getValue();
                String cls = value == null ? "null" : value.getClass().getName();
                System.out.println("[MCLoader/BlockState]   variant='" + e.getKey() + "' -> " + cls);
            }
        } catch (ReflectiveOperationException e) {
            System.out.println("[MCLoader/BlockState] probe failed: " + e);
        }
    }
}
