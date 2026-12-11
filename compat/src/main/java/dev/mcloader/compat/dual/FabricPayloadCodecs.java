package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 给 vanilla 的 {@code CustomPacketPayload$1} codec 实例装上 Fabric 的
 * {@code customPayloadTypeProvider}。
 *
 * <p>为什么必须"按实例"装，而不是按 payload id 全局查：
 * 同一个 id 在不同 (协议, 方向) 下对应<em>不同</em>的 payload 类。实测
 * {@code fabric:accepted_attachments_v1} 同时注册在
 * {@code serverboundConfiguration}（{@code ServerboundAcceptedAttachmentsPayload}）、
 * {@code clientboundConfiguration}（{@code ClientboundRequestAcceptedAttachmentsPayload}）
 * 和 {@code clientboundPlay}。按 id 全局查会拿到 clientbound 的 codec 去编码
 * serverbound 的 payload，报
 * <pre>
 * IllegalStateException: Can't encode 'ServerboundAcceptedAttachmentsPayload[...]',
 *   expected '...ClientboundRequestAcceptedAttachmentsPayload@...'
 * </pre>
 *
 * <p>Fabric 原本的做法就是在 {@code ClientboundCustomPayloadPacket.<clinit>} /
 * {@code ServerboundCustomPayloadPacket.<clinit>} 里，每创建一个 codec 就装一个
 * 自带方向信息的 provider（{@code @WrapOperation}）。这里不改写那两条 mixin，
 * 而是在 clinit 里每次 {@code CustomPacketPayload.codec(...)} 返回后直接补一句
 * {@code install(codec, direction)}，用 {@link Proxy} 造出等价的 provider。
 *
 * <p>provider 的方向判定与 Fabric 原实现一致：
 * <ul>
 *   <li>clientbound gameplay codec → {@code CLIENTBOUND_PLAY}</li>
 *   <li>clientbound config codec → {@code CLIENTBOUND_CONFIGURATION}</li>
 *   <li>serverbound codec（play/config 共用）→ 看 buf 是不是
 *       {@code RegistryFriendlyByteBuf}：是则 {@code SERVERBOUND_PLAY}，
 *       否则 {@code SERVERBOUND_CONFIGURATION}</li>
 * </ul>
 */
public final class FabricPayloadCodecs {
    public static final String CLIENTBOUND_PLAY = "CLIENTBOUND_PLAY";
    public static final String CLIENTBOUND_CONFIGURATION = "CLIENTBOUND_CONFIGURATION";
    public static final String SERVERBOUND_PLAY = "SERVERBOUND_PLAY";
    public static final String SERVERBOUND_CONFIGURATION = "SERVERBOUND_CONFIGURATION";
    /** vanilla（未打补丁）版本 play/config 共用一个 serverbound codec，只能靠 buf 类型判断。 */
    public static final String SERVERBOUND = "SERVERBOUND";

    private static final AtomicInteger INSTALLED = new AtomicInteger();

    private static volatile boolean resolved;
    private static volatile Method getMethod;
    private static volatile Object clientboundPlay;
    private static volatile Object clientboundConfiguration;
    private static volatile Object serverboundPlay;
    private static volatile Object serverboundConfiguration;
    private static volatile Class<?> registryFriendlyByteBuf;
    private static volatile Class<?> providerInterface;

    /**
     * NeoForge 自己的 {@code NetworkRegistry.getCodec(id, protocol, flow)}。
     * 用来判断某个 id 是不是 NeoForge 自己已经认领的——是的话必须让路。
     *
     * <p>实例：{@code c:version} 这个 id 两边都用。
     * NeoForge 用 {@code net.neoforged.neoforge.network.payload.CommonVersionPayload}，
     * Fabric 用 {@code net.fabricmc.fabric.impl.networking.CommonVersionPayload}。
     * provider 如果无条件把 Fabric 的 codec 顶上去，NeoForge 自己发的
     * {@code c:version} 就会被 Fabric 的 codec 编码，报
     * {@code ClassCastException: CommonVersionPayload cannot be cast to CommonVersionPayload}
     * （两个同名不同包的类）。
     */
    private static volatile Method neoForgeGetCodec;
    private static volatile Object protocolPlay;
    private static volatile Object protocolConfiguration;
    private static volatile Object flowClientbound;
    private static volatile Object flowServerbound;

    private FabricPayloadCodecs() {
    }

    /** 由 codec 的 clinit 在每次 {@code CustomPacketPayload.codec(...)} 之后调用。 */
    public static void install(Object codec, String direction) {
        if (codec == null || direction == null) {
            return;
        }
        try {
            Field field;
            try {
                field = codec.getClass().getDeclaredField("customPayloadTypeProvider");
            } catch (NoSuchFieldException e) {
                // CustomPayloadStreamCodecMixin 没织上，这个 codec 装不了 provider。
                log("no provider field on " + codec.getClass().getName() + " (mixin missing)");
                return;
            }
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(codec.getClass());
            field.setAccessible(true);
            if (field.get(codec) != null) {
                // Fabric 自己的 @WrapOperation 已经装好了，别覆盖。
                log("provider already installed on " + direction + " codec");
                return;
            }
            bind(codec);
            Object provider = Proxy.newProxyInstance(
                    codec.getClass().getClassLoader(),
                    new Class<?>[] {providerInterface},
                    (proxy, method, args) -> {
                        if ("get".equals(method.getName()) && args != null && args.length == 3) {
                            return resolve(direction, args[0], args[1], (Boolean) args[2]);
                        }
                        return switch (method.getName()) {
                            case "toString" -> "MCLoaderFabricPayloadProvider[" + direction + "]";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> null;
                        };
                    });
            field.set(codec, provider);
            log("provider installed on " + direction + " codec (" + INSTALLED.incrementAndGet() + ")");
        } catch (Throwable t) {
            log("provider install failed for " + direction + ": " + t);
        }
    }

    private static void bind(Object codec) throws Exception {
        if (resolved) {
            return;
        }
        synchronized (FabricPayloadCodecs.class) {
            if (resolved) {
                return;
            }
            ClassLoader loader = codec.getClass().getClassLoader();
            Class<?> ptri = Class.forName(
                    "net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl", false, loader);
            Class<?> identifier = Class.forName("net.minecraft.resources.Identifier", false, loader);
            Class<?> friendly = Class.forName("net.minecraft.network.FriendlyByteBuf", false, loader);
            Class<?> registryFriendly = Class.forName(
                    "net.minecraft.network.RegistryFriendlyByteBuf", false, loader);
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(ptri);
            dev.mcloader.compat.ToolAgent.ensureModuleOpen(registryFriendly);

            Method get = ptri.getMethod("get", identifier, boolean.class);
            Object cbp = staticField(ptri, "CLIENTBOUND_PLAY");
            Object cbc = staticField(ptri, "CLIENTBOUND_CONFIGURATION");
            Object sbp = staticField(ptri, "SERVERBOUND_PLAY");
            Object sbc = staticField(ptri, "SERVERBOUND_CONFIGURATION");

            providerInterface = Class.forName(
                    "net.fabricmc.fabric.impl.networking.CustomPayloadTypeProvider", false, loader);

            // NeoForge 侧：判断 id 是否已被 NeoForge 认领。
            try {
                Class<?> networkRegistry = Class.forName(
                        "net.neoforged.neoforge.network.registration.NetworkRegistry", false, loader);
                Class<?> protocol = Class.forName(
                        "net.minecraft.network.ConnectionProtocol", false, loader);
                Class<?> flow = Class.forName(
                        "net.minecraft.network.protocol.PacketFlow", false, loader);
                dev.mcloader.compat.ToolAgent.ensureModuleOpen(networkRegistry);
                neoForgeGetCodec = networkRegistry.getMethod("getCodec", identifier, protocol, flow);
                protocolPlay = protocol.getField("PLAY").get(null);
                protocolConfiguration = protocol.getField("CONFIGURATION").get(null);
                flowClientbound = flow.getField("CLIENTBOUND").get(null);
                flowServerbound = flow.getField("SERVERBOUND").get(null);
            } catch (Throwable t) {
                log("NeoForge getCodec unavailable, will not defer to NeoForge: " + t);
                neoForgeGetCodec = null;
            }

            getMethod = get;
            clientboundPlay = cbp;
            clientboundConfiguration = cbc;
            serverboundPlay = sbp;
            serverboundConfiguration = sbc;
            registryFriendlyByteBuf = registryFriendly;
            resolved = true;
            int count = 0;
            for (Object r : new Object[] {cbp, cbc, sbp, sbc}) {
                if (r != null) {
                    count++;
                }
            }
            log("bound to Fabric PayloadTypeRegistry (" + count + " registries, friendly="
                    + friendly.getSimpleName() + ", neoForgeDefer=" + (neoForgeGetCodec != null) + ")");
        }
    }

    private static Object resolve(String direction, Object buf, Object id, boolean isDecoding) {
        try {
            Object registry;
            Object protocol;
            Object flow;
            if (CLIENTBOUND_PLAY.equals(direction)) {
                registry = clientboundPlay;
                protocol = protocolPlay;
                flow = flowClientbound;
            } else if (CLIENTBOUND_CONFIGURATION.equals(direction)) {
                registry = clientboundConfiguration;
                protocol = protocolConfiguration;
                flow = flowClientbound;
            } else if (SERVERBOUND_PLAY.equals(direction)) {
                registry = serverboundPlay;
                protocol = protocolPlay;
                flow = flowServerbound;
            } else if (SERVERBOUND_CONFIGURATION.equals(direction)) {
                registry = serverboundConfiguration;
                protocol = protocolConfiguration;
                flow = flowServerbound;
            } else {
                // vanilla 版 serverbound 的 play / configuration 共用一个 codec，
                // 用 buf 类型区分：play 阶段是 RegistryFriendlyByteBuf。
                boolean play = registryFriendlyByteBuf != null
                        && registryFriendlyByteBuf.isInstance(buf);
                registry = play ? serverboundPlay : serverboundConfiguration;
                protocol = play ? protocolPlay : protocolConfiguration;
                flow = flowServerbound;
            }
            if (registry == null) {
                return null;
            }
            Object typeAndCodec = getMethod.invoke(registry, id, isDecoding);
            if (typeAndCodec == null) {
                return null;
            }
            // 只有 Fabric 认识的 id 才需要问 NeoForge，避免每个封包都多一次反射。
            // NeoForge 也认领了同名 id 时让路（c:version 这类两边同名不同类的场景）。
            if (neoForgeGetCodec != null && protocol != null && flow != null) {
                try {
                    if (neoForgeGetCodec.invoke(null, id, protocol, flow) != null) {
                        return null;
                    }
                } catch (Throwable ignored) {
                    // getCodec 对未注册的 id 可能抛异常，当作"NeoForge 没有"处理。
                }
            }
            return typeAndCodec;
        } catch (Throwable t) {
            log("provider resolve failed (" + direction + "): " + t);
            return null;
        }
    }

    private static Object staticField(Class<?> owner, String name) {
        try {
            return owner.getField(name).get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String message) {
        org.slf4j.LoggerFactory.getLogger("MCLoader/Compat").info("[MCLoader/Compat] {}", message);
    }
}
