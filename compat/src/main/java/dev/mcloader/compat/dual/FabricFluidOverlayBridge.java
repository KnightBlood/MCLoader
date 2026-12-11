package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * 把 Fabric 的流体 overlay 透明块判定接进 NeoForge patched 的
 * {@code FluidRenderer#tesselate}。
 *
 * <h2>为什么不能沿用 Fabric 的 mixin</h2>
 * Fabric 的 {@code FluidRendererMixin#modifyNonOverlayCheck} 用 MixinExtras 表达式注入：
 * <pre>
 *   &#64;Definition(id = "HalfTransparentBlock", type = HalfTransparentBlock.class)
 *   &#64;Expression("? instanceof HalfTransparentBlock")
 *   &#64;ModifyExpressionValue(method = "tesselate", at = &#64;At("MIXINEXTRAS:EXPRESSION"))
 * </pre>
 * 它要抓的是 vanilla 里那句 {@code block instanceof HalfTransparentBlock}。
 * NeoForge 26.3 把这段判定整个换成了一次可扩展的调用：
 * <pre>
 *   BlockState.shouldDisplayFluidOverlay(BlockAndLightGetter, BlockPos, FluidState)Z
 * </pre>
 * 表达式一个都匹配不到 → {@code (0/1) succeeded, Scanned 0 target(s)}
 * → critical injection failure → {@code FluidRenderer} 加载失败（dual87 实测，
 * 表现是进世界后渲染线程 FATAL）。
 *
 * <h2>替代方案（对齐 FFAPI 语义）</h2>
 * FFAPI 的做法是把 {@code @At} 改指向 {@code shouldDisplayFluidOverlay}，
 * 并用 {@code isBlockTransparent(block, original)} —— 即
 * <b>Fabric 有注册谓词就用 Fabric 的，没注册就保留 NeoForge 自己的判定</b>。
 * 它的 handler 形参从 {@code Block} 换成了 {@code BlockState}，
 * 这不是 {@code @At} remap 能表达的（还要改 {@code @Local} 名字和方法体），
 * 所以在字节码层做等价替换：
 *
 * <p>把
 * <pre>
 *   INVOKEVIRTUAL BlockState.shouldDisplayFluidOverlay(BlockAndLightGetter, BlockPos, FluidState)Z
 * </pre>
 * 换成
 * <pre>
 *   INVOKESTATIC FabricFluidOverlayBridge.shouldDisplayFluidOverlay(
 *       Object, Object, Object, Object)Z
 * </pre>
 * 栈形状完全一致（4 个引用进、1 个 boolean 出），不新增跳转目标，
 * stackmap frame 不需要重算。
 *
 * <p>注意不能用 {@code FluidRenderingRegistryImpl.isBlockTransparent(Block)} 单参版：
 * 它对未注册的块会退回 {@code instanceof HalfTransparentBlock || LeavesBlock}，
 * 会把 NeoForge 自己（以及 mod 通过 {@code IBlockExtension} 覆盖）的判定冲掉。
 * 这里直接读私有静态表 {@code TRANSPARENCY_FOR_OVERLAY}，
 * 只有真的注册过才接管。
 */
public final class FabricFluidOverlayBridge {

    private static volatile boolean initialized;
    private static volatile boolean ready;

    private static Method shouldDisplayFluidOverlay;
    private static Method getBlock;
    private static Field transparencyField;

    private FabricFluidOverlayBridge() {
    }

    private static synchronized void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            ClassLoader loader = FabricFluidOverlayBridge.class.getClassLoader();

            Class<?> blockState = Class.forName("net.minecraft.world.level.block.state.BlockState", false, loader);
            // 形参类型写在 NeoForge 的 IBlockStateExtension 里（BlockAndLightGetter / BlockPos /
            // FluidState），但不同版本重定位后 owner 可能变，按"名字 + 3 个形参"找更稳。
            for (Method m : blockState.getMethods()) {
                if ("shouldDisplayFluidOverlay".equals(m.getName()) && m.getParameterCount() == 3) {
                    shouldDisplayFluidOverlay = m;
                    break;
                }
            }
            if (shouldDisplayFluidOverlay == null) {
                throw new NoSuchMethodException("BlockState.shouldDisplayFluidOverlay/3");
            }
            getBlock = blockState.getMethod("getBlock");

            Class<?> registryImpl = Class.forName(
                    "net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingRegistryImpl",
                    false, loader);
            transparencyField = registryImpl.getDeclaredField("TRANSPARENCY_FOR_OVERLAY");
            transparencyField.setAccessible(true);
            ready = true;
        } catch (Throwable t) {
            ready = false;
        }
    }

    /**
     * @param blockState 原调用接收者（{@code BlockState}）
     * @param getter     {@code BlockAndLightGetter}
     * @param pos        {@code BlockPos}
     * @param fluidState {@code FluidState}
     * @return 是否绘制流体 overlay
     */
    public static boolean shouldDisplayFluidOverlay(Object blockState, Object getter,
                                                    Object pos, Object fluidState) {
        boolean original;
        try {
            original = (boolean) shouldDisplayFluidOverlay.invoke(blockState, getter, pos, fluidState);
        } catch (Throwable t) {
            // 拿不到 NeoForge 的判定就只能放行 overlay（与原版行为一致）
            return true;
        }

        init();
        if (!ready) {
            return original;
        }
        try {
            Object block = getBlock.invoke(blockState);
            Object map = transparencyField.get(null);
            if (map instanceof Map<?, ?> m) {
                Object registered = m.get(block);
                if (registered instanceof Boolean b) {
                    return b;
                }
            }
        } catch (Throwable ignored) {
            // Fabric 侧没注册任何谓词时保持 NeoForge 的结论
        }
        return original;
    }
}
