package dev.mcloader.compat.dual;

import java.lang.reflect.Method;

/**
 * 把 Fabric 的 {@code FabricItem#allowContinuingBlockBreaking} 接进 NeoForge patched 的
 * {@code MultiPlayerGameMode#sameDestroyTarget}。
 *
 * <h2>为什么不能沿用 Fabric 的 mixin</h2>
 * Fabric 的 {@code MultiPlayerGameModeMixin#fabricItemContinueBlockBreakingInject} 是个
 * {@code @Redirect}，挂在
 * {@code ItemStack.isSameItemSameComponents(ItemStack, ItemStack)Z} 上。
 *
 * <p>但 NeoForge 把 vanilla 的
 * <pre>
 *   pos.equals(destroyBlockPos) &amp;&amp; ItemStack.isSameItemSameComponents(destroyingItem, stack)
 * </pre>
 * 改成了
 * <pre>
 *   pos.equals(destroyBlockPos) &amp;&amp; !destroyingItem.shouldCauseBlockBreakReset(stack)
 * </pre>
 * 调用点整个换了，{@code @At} 扫不到 → {@code Scanned 0 target(s)} → critical injection
 * failure → {@code MultiPlayerGameMode} 加载失败，客户端一进世界就崩。
 *
 * <p>注意这里不只是"换了个方法名"：两个判断的<b>极性相反</b>
 * （{@code isSameItemSameComponents}=true 表示没变，{@code shouldCauseBlockBreakReset}=true
 * 表示要重置）。所以不能简单把 {@code @At} 的 target 改过去——那样 handler 返回值的含义
 * 会整体反掉，方块会一直无法破坏。
 *
 * <h2>替代方案</h2>
 * 保留 NeoForge 自己的 {@code shouldCauseBlockBreakReset} 结果，只在它判定"要重置"时，
 * 额外问一次 Fabric：这个物品是否希望继续挖掘。允许继续就把结果压回 {@code false}。
 * <pre>
 *   INVOKEVIRTUAL shouldCauseBlockBreakReset(ItemStack)Z
 *   &lt;-- 注入 --&gt;
 *   ALOAD 0; GETFIELD destroyingItem
 *   ALOAD 2                                  // 新的主手物品
 *   ALOAD 0; GETFIELD minecraft; GETFIELD player
 *   INVOKESTATIC FabricBlockBreakingBridge.shouldReset(Z,Object,Object,Object)Z
 *   IFNE 37                                  // 复用原分支
 * </pre>
 * 栈 1 进 1 出，没有新跳转目标，帧不用动。
 */
public final class FabricBlockBreakingBridge {

    private static volatile Boolean ready;
    private static volatile Method getItem;
    private static volatile Method allowContinuing;

    private FabricBlockBreakingBridge() {}

    private static void init() {
        if (ready != null) {
            return;
        }
        synchronized (FabricBlockBreakingBridge.class) {
            if (ready != null) {
                return;
            }
            boolean ok = false;
            try {
                Class<?> stackCls = Class.forName("net.minecraft.world.item.ItemStack");
                Class<?> fabricItem = Class.forName("net.fabricmc.fabric.api.item.v1.FabricItem");
                Class<?> playerCls = Class.forName("net.minecraft.world.entity.player.Player");

                dev.mcloader.compat.ToolAgent.ensureModuleOpen(stackCls, fabricItem, playerCls);

                getItem = stackCls.getMethod("getItem");
                allowContinuing = fabricItem.getMethod("allowContinuingBlockBreaking",
                        playerCls, stackCls, stackCls);
                ok = true;
            } catch (Throwable t) {
                ok = false;
            }
            ready = ok;
        }
    }

    /**
     * @param vanillaShouldReset NeoForge {@code shouldCauseBlockBreakReset} 的原判定
     * @param destroyingItem     {@code MultiPlayerGameMode.destroyingItem}（开始挖时的物品）
     * @param newStack           当前主手物品
     * @param player             本地玩家
     * @return {@code true} 表示应当重置挖掘进度；{@code false} 表示继续
     */
    public static boolean shouldReset(boolean vanillaShouldReset, Object destroyingItem,
                                      Object newStack, Object player) {
        if (!vanillaShouldReset) {
            return false;
        }
        init();
        if (ready == null || !ready) {
            return true;
        }
        try {
            Object oldItem = getItem.invoke(destroyingItem);
            Object newItem = getItem.invoke(newStack);
            // Fabric 原版的判断就是 oldStack.is(newStack.getItem())：
            // Item 是单例，引用相等即"同一种物品"。
            if (oldItem != newItem) {
                return true;
            }
            Object allow = allowContinuing.invoke(oldItem, player, destroyingItem, newStack);
            return !(boolean) allow;
        } catch (Throwable t) {
            return true;
        }
    }
}
