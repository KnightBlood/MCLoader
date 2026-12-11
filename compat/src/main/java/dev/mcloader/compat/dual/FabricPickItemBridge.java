package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 把 Fabric 的 {@code PlayerPickItemEvents.BLOCK} 接进 NeoForge patched 的
 * {@code ServerGamePacketListenerImpl#handlePickItemFromBlock}。
 *
 * <h2>为什么不能沿用 Fabric 的 mixin</h2>
 * Fabric 的 {@code ServerGamePacketListenerImplMixin#onPickItemFromBlock} 用
 * {@code @WrapOperation} 挂在这个调用上：
 * <pre>
 *   BlockState.getCloneItemStack(LevelReader, BlockPos, boolean)ItemStack
 * </pre>
 * 但 NeoForge 给 {@code getCloneItemStack} 打了 patch，<b>参数顺序变了还多了个 Player</b>：
 * <pre>
 *   BlockState.getCloneItemStack(BlockPos, LevelReader, boolean, Player)ItemStack
 * </pre>
 * 于是 {@code @At} 的描述符扫不到任何调用点，Mixin 报
 * {@code Critical injection failure: ... failed injection check, (0/1) succeeded.
 * Scanned 0 target(s)}，直接让 {@code ServerGamePacketListenerImpl} 类加载失败
 * —— 玩家一 spawn 就崩在 {@code PlayerList.placeNewPlayer}。
 *
 * <h2>替代方案</h2>
 * 两半拼起来，功能一点不少：
 * <ol>
 *   <li>{@code ToolAgent#dropFabricPickItemBlockHandler} 把那个注定失败的方法从 mixin 类里删掉，
 *       让它不再触发 critical 注入错误（只删这一个方法，同一个 mixin 里的
 *       {@code onPickItemFromEntity} / {@code handleInteract} 原样保留）；</li>
 *   <li>{@code ToolAgent#injectPickItemBridge} 在 patched 的
 *       {@code handlePickItemFromBlock} 里、{@code getCloneItemStack} 返回值落到局部变量之后，
 *       插一次本类调用，由它决定是否用 Fabric 事件的结果替换。</li>
 * </ol>
 *
 * <p>注入点选在 {@code getCloneItemStack} 之后而不是之前，是因为 Fabric 原版语义就是
 * "先拿到原版结果，再让事件有机会覆盖"：事件返回 {@code null} 表示不接管，返回
 * 非空 {@code ItemStack} 表示接管（并顺手 {@code tryPickItem}），返回
 * {@code ItemStack.EMPTY} 表示吞掉。
 *
 * <p>返回值用 {@link Object} 而不是 {@code ItemStack}，是为了让本类在编译期不依赖
 * {@code net.minecraft.*}；调用点插入时紧跟一条 {@code CHECKCAST ItemStack}，
 * 验证器的类型推导因此仍然精确。
 */
public final class FabricPickItemBridge {

    private static final String EVENTS = "net.fabricmc.fabric.api.event.player.PlayerPickItemEvents";
    private static final String PICK_IFACE =
            "net.fabricmc.fabric.api.event.player.PlayerPickItemEvents$PickItemFromBlock";
    private static final String LISTENER =
            "net.minecraft.server.network.ServerGamePacketListenerImpl";

    private static volatile Boolean ready;
    private static volatile Object pickEvent;
    private static volatile Method pickInvoker;
    private static volatile Object emptyStack;
    private static volatile Method isEmpty;
    private static volatile Method tryPickItem;

    private FabricPickItemBridge() {}

    private static void init() {
        if (ready != null) {
            return;
        }
        synchronized (FabricPickItemBridge.class) {
            if (ready != null) {
                return;
            }
            boolean ok = false;
            try {
                Class<?> events = Class.forName(EVENTS);
                Class<?> pick = Class.forName(PICK_IFACE);
                Class<?> stackCls = Class.forName("net.minecraft.world.item.ItemStack");
                Class<?> listenerCls = Class.forName(LISTENER);

                // impl 包不导出、tryPickItem 是 private，反射前先让 JPMS 放行。
                dev.mcloader.compat.ToolAgent.ensureModuleOpen(events, stackCls, listenerCls);

                Field blockField = events.getField("BLOCK");
                pickEvent = blockField.get(null);
                pickInvoker = pick.getMethod("onPickItemFromBlock",
                        Class.forName("net.minecraft.server.level.ServerPlayer"),
                        Class.forName("net.minecraft.core.BlockPos"),
                        Class.forName("net.minecraft.world.level.block.state.BlockState"),
                        boolean.class);
                emptyStack = stackCls.getField("EMPTY").get(null);
                isEmpty = stackCls.getMethod("isEmpty");
                tryPickItem = listenerCls.getDeclaredMethod("tryPickItem", stackCls);
                tryPickItem.setAccessible(true);
                ok = pickEvent != null && pickInvoker != null && emptyStack != null;
            } catch (Throwable t) {
                ok = false;
            }
            ready = ok;
        }
    }

    /**
     * @param listener    {@code ServerGamePacketListenerImpl} 实例（{@code tryPickItem} 的接收者）
     * @param player      触发拾取的玩家
     * @param pos         方块坐标
     * @param state       方块状态
     * @param includeData 客户端是否请求带上方块实体数据
     * @param vanilla     原版 {@code getCloneItemStack} 的结果
     * @return 最终要交给 {@code tryPickItem} 的 {@code ItemStack}
     */
    public static Object override(Object listener, Object player, Object pos, Object state,
                                  boolean includeData, Object vanilla) {
        init();
        if (ready == null || !ready) {
            return vanilla;
        }
        try {
            Object stack = pickInvoker.invoke(pickEvent, player, pos, state, includeData);
            if (stack == null) {
                // 事件不接管，走原版结果
                return vanilla;
            }
            boolean empty;
            try {
                empty = (boolean) isEmpty.invoke(stack);
            } catch (Throwable t) {
                empty = false;
            }
            if (!empty) {
                try {
                    tryPickItem.invoke(listener, stack);
                } catch (Throwable ignored) {
                    // 拾取失败不影响主流程
                }
            }
            // 与 Fabric 原版一致：接管后返回 EMPTY，阻止原版 data-inclusion 行为
            return emptyStack;
        } catch (Throwable t) {
            return vanilla;
        }
    }
}
