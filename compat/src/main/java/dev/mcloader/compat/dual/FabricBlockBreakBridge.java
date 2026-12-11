package dev.mcloader.compat.dual;

import java.lang.reflect.Method;

/**
 * 桥接 Fabric 的 {@code PlayerBlockBreakEvents} 到 NeoForge 的
 * {@code ServerPlayerGameMode#destroyBlock(BlockPos)}。
 *
 * 在 {@code destroyBlock} 字节码层插入两个切点：
 * <ol>
 *   <li>Before: {@code blockEntity} 获取后、{@code GameMasterBlock} 检查前，调用
 *       {@code PlayerBlockBreakEvents.Before.invoker().beforeBlockBreak(level, player,
 *       pos, state, blockEntity)}。返回 {@code false} 时取消破坏（返回 {@code false}）。</li>
 *   <li>After: 方法返回 {@code true} 之前，调用
 *       {@code PlayerBlockBreakEvents.After.invoker().afterBlockBreak(...)}。</li>
 * </ol>
 *
 * 两套判定与 NeoForge 原生的 {@code BreakBlockEvent} 并行，不是二选一：
 * NeoForge 的 {@code CommonHooks.fireBlockBreak} 先触发，若未取消再走 Fabric Before；
 * Fabric 若返回 {@code false}，方块不被破坏。
 *
 * <p>实现模式与 {@link FabricEnchantmentBridge} 一致：方法签名用 {@link Object} 参数，
 * 所有 Minecraft/Fabric 类在运行时通过 {@code Class.forName} 解析，构建时不依赖
 * {@code net.minecraft.*}；失败时优雅降级（允许破坏）。
 */
public final class FabricBlockBreakBridge {

    private static final String EVENT_CLASS =
            "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents";
    private static final String BEFORE_CLASS =
            "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents$Before";
    private static final String AFTER_CLASS =
            "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents$After";

    private static volatile Boolean initialized;
    private static volatile Object beforeEvent;
    private static volatile Method beforeInvoker;
    private static volatile Object afterEvent;
    private static volatile Method afterInvoker;

    private FabricBlockBreakBridge() {}

    /**
     * 延迟初始化 Fabric 事件。首次方块破坏时激活。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void init() {
        if (initialized != null) {
            return;
        }
        synchronized (FabricBlockBreakBridge.class) {
            if (initialized != null) {
                return;
            }
            boolean ok = false;
            try {
                Class<?> beforeClazz = Class.forName(BEFORE_CLASS.replace('/', '.'));
                Class<?> eventClazz = Class.forName(EVENT_CLASS.replace('/', '.'));
                Class<?> afterClazz = Class.forName(AFTER_CLASS.replace('/', '.'));

                Class<?> levelClazz = Class.forName("net.minecraft.world.level.Level");
                Class<?> playerClazz = Class.forName("net.minecraft.world.entity.player.Player");
                Class<?> posClazz = Class.forName("net.minecraft.core.BlockPos");
                Class<?> stateClazz = Class.forName("net.minecraft.world.level.block.state.BlockState");
                Class<?> beClazz = Class.forName("net.minecraft.world.level.block.entity.BlockEntity");

                // Before.invoker().beforeBlockBreak(Level, Player, BlockPos, BlockState, BlockEntity) -> boolean
                beforeInvoker = beforeClazz.getMethod("beforeBlockBreak",
                        levelClazz, playerClazz, posClazz, stateClazz, beClazz);
                // PlayerBlockBreakEvents.before() -> Event<Before>
                Method beforeGetter = eventClazz.getMethod("before");
                beforeEvent = beforeGetter.invoke(null);

                // After.invoker().afterBlockBreak(Level, Player, BlockPos, BlockState, BlockEntity) -> void
                afterInvoker = afterClazz.getMethod("afterBlockBreak",
                        levelClazz, playerClazz, posClazz, stateClazz, beClazz);
                // PlayerBlockBreakEvents.after() -> Event<After>
                Method afterGetter = eventClazz.getMethod("after");
                afterEvent = afterGetter.invoke(null);

                ok = true;
            } catch (Throwable t) {
                // Fabric API 不可用，静默降级
            }
            initialized = ok;
        }
    }

    /**
     * 在方块破坏前调用 Fabric Before 事件。
     *
     * @return {@code true} 表示允许继续破坏；{@code false} 表示取消。
     */
    public static boolean beforeBlockBreak(Object level, Object player, Object pos,
                                           Object state, Object blockEntity) {
        init();
        if (initialized == null || !initialized
                || beforeEvent == null || beforeInvoker == null) {
            return true; // 降级：允许破坏
        }
        try {
            return (boolean) beforeInvoker.invoke(beforeEvent,
                    level, player, pos, state, blockEntity);
        } catch (Throwable t) {
            return true; // 出错时允许破坏
        }
    }

    /**
     * 在方块破坏完成后调用 Fabric After 事件。
     */
    public static void afterBlockBreak(Object level, Object player, Object pos,
                                       Object state, Object blockEntity) {
        init();
        if (initialized == null || !initialized
                || afterEvent == null || afterInvoker == null) {
            return;
        }
        try {
            afterInvoker.invoke(afterEvent, level, player, pos, state, blockEntity);
        } catch (Throwable t) {
            // 忽略
        }
    }
}
