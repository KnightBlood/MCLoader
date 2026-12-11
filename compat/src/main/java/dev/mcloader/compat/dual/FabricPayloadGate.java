package dev.mcloader.compat.dual;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fabric 自定义 payload 在 NeoForge 侧的通行证。
 *
 * <p>背景：Fabric 的 networking 把 payload 类型注册在自己的
 * {@code PayloadTypeRegistry} 里，NeoForge 完全不知情。而 NeoForge 在
 * {@code ServerCommonPacketListenerImpl.send} / {@code ClientCommonPacketListenerImpl.send}
 * 里会调用 {@code NetworkRegistry.checkPacket}，规则是：
 * <pre>
 *   BUILTIN_PAYLOADS 里有 → 放行
 *   命名空间是 minecraft  → 放行
 *   hasChannel(连接, id)  → 放行
 *   否则 → UnsupportedOperationException("Payload %s may not be sent to the client!")
 * </pre>
 * {@code hasChannel} 看的是 NeoForge 自己的协商结果，只包含 NeoForge 注册过的
 * payload。Fabric 的通道永远不在里面，于是任何 Fabric 自定义 payload 都发不出去。
 *
 * <p>实例：{@code fabric-mod-protocol-api-v1} 的 {@code SyncConfigurationTask}
 * 在配置阶段一开始就 {@code listener.send(new ClientboundCustomPayloadPacket(
 * ClientboundModProtocolRequestPayload))}，早于任何通道协商，于是进世界时直接
 * 断连：{@code Payload fabric:mod_protocol/request/v1 may not be sent to the client!}
 *
 * <p>桥接方式：Fabric 侧每注册一个 payload 类型，就把它的 id 记到这里；
 * NeoForge 的 checkPacket 在抛异常之前先问一句"这是不是 Fabric 认识的 payload"，
 * 是就放行。这样 NeoForge 的检查对 NeoForge 自己的 payload 仍然生效，
 * 对 Fabric 的 payload 则交回 Fabric 自己的通道跟踪（Fabric 的
 * {@code ServerPlayNetworking.send} / {@code canSend} 本来就会校验）。
 */
public final class FabricPayloadGate {
    /** Fabric PayloadTypeRegistry 注册过的 payload id（字符串形式，跨模块安全）。 */
    private static final Set<String> RECORDED = ConcurrentHashMap.newKeySet();

    /** 放行次数，仅用于诊断日志。 */
    private static final AtomicInteger ALLOWED = new AtomicInteger();

    private FabricPayloadGate() {
    }

    /** 由 Fabric 的 PayloadTypeRegistryImpl.register* 在入口处调用。 */
    public static void record(String id) {
        if (id != null) {
            RECORDED.add(id);
        }
    }

    /**
     * 由 NeoForge 的 {@code NetworkRegistry.hasChannel(Connection, ConnectionProtocol, Identifier)}
     * 末尾调用，替换原来的 {@code Set.contains(id)}。
     *
     * <p>为什么改这里而不是改 {@code checkPacket}：{@code hasChannel} 的最后一个分支是
     * "ad-hoc 通道集合里有没有这个 id"。把它换成"ad-hoc 集合里有，或者 Fabric 认识这个 id"，
     * 栈形状完全不变（2 入 1 出），不需要插入任何分支，也就不需要伪造栈映射帧。
     * 之前直接在 {@code checkPacket} 里插 {@code if (...) return;} 就是因为新加的
     * 局部变量槽没体现在 F_SAME 帧里，触发了
     * {@code VerifyError: Bad local variable type}。
     *
     * @param adHoc NeoForge 自己的 ad-hoc 通道集合
     * @param id    payload 的 {@code Identifier}（以 Object 接收，避免跨模块类型依赖）
     */
    public static boolean knownOrContains(Set<?> adHoc, Object id) {
        if (adHoc != null && adHoc.contains(id)) {
            return true;
        }
        if (id == null || RECORDED.isEmpty()) {
            return false;
        }
        String key;
        try {
            key = id.toString();
        } catch (RuntimeException e) {
            return false;
        }
        if (!RECORDED.contains(key)) {
            return false;
        }
        int n = ALLOWED.incrementAndGet();
        if (n <= 3 || n % 500 == 0) {
            org.slf4j.LoggerFactory.getLogger("MCLoader/Compat")
                    .info("[MCLoader/Compat] payload gate: allowed Fabric payload {} (total {})", key, n);
        }
        return true;
    }

    /** 已记录的 Fabric payload 数量。 */
    public static int recordedCount() {
        return RECORDED.size();
    }
}
