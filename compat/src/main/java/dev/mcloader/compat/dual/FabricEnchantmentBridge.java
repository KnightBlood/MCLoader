package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric {@code EnchantmentEvents.ALLOW_ENCHANTING} 到 NeoForge
 * {@code IItemExtension#supportsEnchantment} 的桥。
 *
 * <h2>为什么需要</h2>
 * Fabric 的 {@code item.AnvilMenuMixin#callAllowEnchantingEvent}、
 * {@code EnchantCommandMixin}、{@code EnchantRandomlyFunctionMixin} 三处
 * {@code @Redirect}/{@code @WrapOperation} 拦的都是
 * {@code enchantment.canEnchant(ItemStack)}，用它发
 * {@code EnchantmentEvents.ALLOW_ENCHANTING} 让 mod 能否决"这个附魔能不能加到这个物品上"。
 *
 * <p>NeoForge 26.3 把这三处全换成
 * {@code ItemStack.supportsEnchantment(Holder<Enchantment>)}，并在
 * {@code IItemExtension} 上开放同名的 default 方法作为扩展点。
 * 接收者与参数类型全变（{@code Enchantment} → {@code ItemStack}，
 * {@code ItemStack} → {@code Holder<Enchantment>}），
 * {@code @Redirect} 的 handler 签名无法适配，只能 DROP —— 但 DROP 会让
 * Fabric 的这个事件彻底失效。
 *
 * <h2>做法</h2>
 * 用 agent 把 {@code ItemStack.supportsEnchantment} 织成
 * "先算 NeoForge 原生结果，再问 Fabric 事件，TriState.FALSE 则否决"。
 * 与 {@link DfuTaggedChoiceBridge} 同一手法：字节码层把两套扩展点串起来。
 *
 * <h2>真实 API 形状（实测自 fabric-item-api-v1 14.8.4）</h2>
 * <pre>
 *   EnchantmentEvents.ALLOW_ENCHANTING : Event&lt;AllowEnchanting&gt;
 *   AllowEnchanting.allowEnchanting(Holder&lt;Enchantment&gt;, ItemStack, EnchantingContext) : TriState
 * </pre>
 * {@code TriState} 三值：{@code TRUE} 允许 / {@code FALSE} 否决 / {@code DEFAULT} 不表态。
 * 所以只有 {@code FALSE} 才否决 —— 这与 Fabric 原语义一致。
 */
public final class FabricEnchantmentBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final String EVENTS_CLASS = "net.fabricmc.fabric.api.item.v1.EnchantmentEvents";
    private static final String EVENT_FIELD = "ALLOW_ENCHANTING";
    private static final String ENCHANTING_CONTEXT = "net.fabricmc.fabric.api.item.v1.EnchantingContext";

    private static volatile Object invoker;
    private static volatile Method allowEnchanting;
    private static volatile Object contextValue;
    private static volatile boolean unavailable;

    private FabricEnchantmentBridge() {}

    /**
     * 由 agent 织入 {@code ItemStack.supportsEnchantment(Holder)} 的返回处：
     * <pre>
     *   boolean neo = &lt;原始返回值&gt;;
     *   return FabricEnchantmentBridge.allow(this, holder, neo);
     * </pre>
     *
     * @param stack    {@code ItemStack} 本身
     * @param holder   {@code Holder<Enchantment>}
     * @param original NeoForge 原生判定结果
     * @return 两套判定都通过才为 true
     */
    public static boolean allow(Object stack, Object holder, boolean original) {
        if (!original) {
            // NeoForge 已否决；Fabric 事件只能进一步收紧，不能放宽 ——
            // 与 Fabric 自身语义一致（ALLOW_ENCHANTING 是否决权，不是授权权）。
            return false;
        }
        if (unavailable) {
            return true;
        }
        try {
            Method method = resolve();
            if (method == null) {
                return true;
            }
            Object triState = method.invoke(invoker, holder, stack, contextValue);
            // TriState.FALSE 才否决；TRUE / DEFAULT 都放行。
            return triState == null || triState.toString().equals("TRUE")
                    || triState.toString().equals("DEFAULT");
        } catch (ReflectiveOperationException | RuntimeException e) {
            unavailable = true;
            LOGGER.warn("Fabric ALLOW_ENCHANTING bridge disabled after failure", e);
            return true;
        }
    }

    private static Method resolve() throws ReflectiveOperationException {
        if (allowEnchanting != null) {
            return allowEnchanting;
        }
        synchronized (FabricEnchantmentBridge.class) {
            if (allowEnchanting != null) {
                return allowEnchanting;
            }
            ClassLoader tcl = Thread.currentThread().getContextClassLoader();
            Class<?> eventsClass = Class.forName(EVENTS_CLASS, true, tcl);
            Field eventField = eventsClass.getField(EVENT_FIELD);
            Object event = eventField.get(null);
            // Event#invoker() 返回事件分发器
            Object dispatcher = event.getClass().getMethod("invoker").invoke(event);
            invoker = dispatcher;

            for (Method candidate : dispatcher.getClass().getMethods()) {
                if (candidate.getParameterCount() != 3) {
                    continue;
                }
                if (candidate.getReturnType() == void.class) {
                    continue;
                }
                Class<?>[] params = candidate.getParameterTypes();
                if (!params[0].getSimpleName().equals("Holder")
                        || !params[1].getSimpleName().equals("ItemStack")) {
                    continue;
                }
                candidate.setAccessible(true);
                allowEnchanting = candidate;
            }
            if (allowEnchanting == null) {
                unavailable = true;
                LOGGER.warn("Fabric ALLOW_ENCHANTING has no (Holder, ItemStack, ?)->TriState method;"
                        + " bridge disabled");
                return null;
            }
            // EnchantingContext 是枚举，取一个代表值。它只是"在什么场景下询问"的上下文，
            // 三个值（ENCHANTING_TABLE / ANVIL / COMMAND）对否决语义没有影响。
            contextValue = resolveContext(tcl);
            return allowEnchanting;
        }
    }

    private static Object resolveContext(ClassLoader tcl) {
        try {
            Class<?> contextClass = Class.forName(ENCHANTING_CONTEXT, true, tcl);
            Object[] constants = contextClass.getEnumConstants();
            if (constants != null && constants.length > 0) {
                return constants[0];
            }
        } catch (ClassNotFoundException | RuntimeException ignored) {
            // 老版本没有该枚举；传 null 也能跑
        }
        return null;
    }

    /** 诊断。 */
    public static List<String> describe() {
        return List.of("ALLOW_ENCHANTING bridge: " + (unavailable ? "disabled" : "active"));
    }
}
