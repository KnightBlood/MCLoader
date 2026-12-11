package dev.mcloader.compat.mixin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 在 Mixin 读取 mixin 类之后、应用之前，改写它的注入点注解。
 *
 * <p>为什么必须挂在这里：Mixin 通过
 * {@code IMixinService.getBytecodeProvider().getClassNode(className, true, flags)}
 * 读取 mixin 类，走的是资源流 + 自行解析，<b>不经过 JVM 的 ClassFileLoadHook</b>。
 * 因此 {@code -javaagent} 的 transformer 对它完全不可见（实测 transform 从未进入）。
 * 唯一能改到的地方就是这条返回 {@link ClassNode} 的路径。
 *
 * <p>表由 {@code -Dmcloader.mixinRemap=<file>} 指定；未配置时本类直接放行，
 * 零开销。
 */
public final class MixinClassNodeBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final InjectionRemapTable TABLE = load();

    /**
     * 接口引用改写表：Fabric 内部接口内部名 -> 工具提供的桥接口内部名。
     *
     * <p>背景见 DfuTaggedChoiceBridge：DFU 在 app loader 上，Mixin 够不到。
     * Fabric 的 TaggedChoiceExtension 等接口由 TRANSFORMER 模块定义，而
     * ModuleClassLoader.loadClass 按 packageLookup 委托——Fabric 包名永远由
     * Fabric 模块自己加载，无法让 app loader 上的 DFU 类实现它。
     * 工具的桥接口放在<b>没有任何模块占用的包</b>里，由 app classpath 提供，
     * TRANSFORMER 与 app loader 都能看到同一个 Class；把 Fabric 侧引用与
     * DFU 侧实现都改写到桥接口上，类型同一性就成立了。
     */
    private static final Map<String, String> INTERFACE_REWRITES = Map.of(
            "net/fabricmc/fabric/impl/dimension/TaggedChoiceExtension",
            "dev/mcloader/compat/dual/bridge/TaggedChoiceExtension",
            "net/fabricmc/fabric/impl/dimension/TaggedChoiceTypeExtension",
            "dev/mcloader/compat/dual/bridge/TaggedChoiceTypeExtension");

    private MixinClassNodeBridge() {}

    private static InjectionRemapTable load() {
        // 与 ToolAgent.loadInjectionRemap 保持同一套优先级：
        // 显式 -Dmcloader.mixinRemap=<file> > jar 内置资源。
        // 两处都读表（一处给 ToolAgent 统计，一处给这里的 ClassNode 改写），
        // 如果来源不一致会出现"日志说加载了 N 条、实际改写用空表"的诡异现象。
        String path = System.getProperty("mcloader.mixinRemap");
        if (path != null && !path.isBlank()) {
            try {
                return InjectionRemapTable.load(Path.of(path));
            } catch (Exception e) {
                // 落到内置资源
            }
        }
        try (var in = MixinClassNodeBridge.class.getResourceAsStream(
                "/mcloader-injection-remap.properties")) {
            if (in == null) {
                return InjectionRemapTable.empty();
            }
            return InjectionRemapTable.load(in);
        } catch (Exception e) {
            return InjectionRemapTable.empty();
        }
    }

    /**
     * @param node  Mixin 刚解析出来的 mixin 类
     * @param ignored Mxin 传入的类名（以 {@code node.name} 为准）
     * @return 同一个 node（原地改写），便于直接替换返回值
     */
    public static ClassNode rewrite(ClassNode node, String ignored) {
        if (node == null || TABLE.isEmpty()) {
            return node;
        }
        boolean diag = Boolean.getBoolean("mcloader.diag");
        try {
            if (diag) {
                LOGGER.info("[MCLoader/Compat] classNode seen: " + node.name
                        + " (affects=" + TABLE.affects(node.name.replace('/', '.')) + ")");
            }
            rewriteInterfaceReferences(node);
            rewriteNetworkingAccessor(node);
            neutralizeUnknownAddonThrow(node);
            noopFabricPipOnReady(node);
            List<String> log = new ArrayList<>();
            int changed = MixinInjectionRewriter.rewrite(node, TABLE, log);
            if (changed > 0 && diag) {
                for (String line : log) {
                    LOGGER.info("[MCLoader/Compat] injection remap: " + line);
                }
            }
        } catch (RuntimeException e) {
            if (diag) {
                LOGGER.info("[MCLoader/Compat] injection remap failed for " + node.name + ": " + e);
            }
        }
        return node;
    }

    /**
     * 把类里所有对 Fabric 扩展接口的引用改写为桥接口：implements、checkcast、
     * invokeinterface、instanceof。只有 Fabric 自己的类（mixin + impl）会被这里碰到；
     * DFU 类由 DfuTaggedChoiceBridge 在 app loader 上织入桥接口本身。
     */
    private static void rewriteInterfaceReferences(ClassNode node) {
        if (INTERFACE_REWRITES.isEmpty()) {
            return;
        }
        boolean touched = false;
        // 类级 implements
        if (node.interfaces != null) {
            for (int i = 0; i < node.interfaces.size(); i++) {
                String rewritten = INTERFACE_REWRITES.get(node.interfaces.get(i));
                if (rewritten != null) {
                    node.interfaces.set(i, rewritten);
                    touched = true;
                }
            }
        }
        // 方法体内引用
        if (node.methods != null) {
            for (var method : node.methods) {
                if (method.instructions == null) {
                    continue;
                }
                for (var insn : method.instructions) {
                    if (insn instanceof org.objectweb.asm.tree.TypeInsnNode type
                            && type.desc != null) {
                        String rewritten = INTERFACE_REWRITES.get(type.desc);
                        if (rewritten != null) {
                            type.desc = rewritten;
                            touched = true;
                        }
                    } else if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && call.owner != null && call.itf) {
                        String rewritten = INTERFACE_REWRITES.get(call.owner);
                        if (rewritten != null) {
                            call.owner = rewritten;
                            touched = true;
                        }
                    }
                }
            }
        }
        if (touched && Boolean.getBoolean("mcloader.diag")) {
            LOGGER.info("[MCLoader/Compat] iface rewrite: " + node.name);
        }
    }

    /**
     * NeoForge 已在 ClientCommonPacketListenerImpl 上提供 public getConnection()。
     * Fabric 的 @Accessor 仍生成同名方法会触发隐式 overwrite 冲突；这里把 accessor
     * 改名为 mcloader$getConnection（显式指向 field connection），调用方在 ToolAgent
     * 的普通类 transform 里同步改名。Mixin 仍把这个类识别为 Accessor，目标已有的
     * public getConnection() 保持原样。
     * 必须在 Mixin 读取 ClassNode 的路径上改：Mixin 类不经过 JVM ClassFileLoadHook。
     */
    private static void rewriteNetworkingAccessor(ClassNode node) {
        // client 与 server accessor 都要改名：NeoForge 在两条链路的目标类上都已有
        // public getConnection()，直接生成同名 @Accessor 会触发隐式 overwrite。
        String simpleName = node.name.substring(node.name.lastIndexOf('/') + 1);
        boolean networkingAccessor = "ClientCommonPacketListenerImplAccessor".equals(simpleName)
                || "ServerCommonPacketListenerImplAccessor".equals(simpleName);
        if (!networkingAccessor || node.methods == null) {
            return;
        }
        String accessorDesc = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
        MethodNode accessor = null;
        for (var method : node.methods) {
            if ("getConnection".equals(method.name)) {
                accessor = method;
                break;
            }
        }
        if (accessor == null) {
            return;
        }
        accessor.name = "mcloader$getConnection";
        for (var list : new java.util.List<?>[] { accessor.visibleAnnotations, accessor.invisibleAnnotations }) {
            if (list == null) {
                continue;
            }
            for (Object item : list) {
                if (item instanceof org.objectweb.asm.tree.AnnotationNode annotation
                        && accessorDesc.equals(annotation.desc)) {
                    annotation.values = new java.util.ArrayList<>();
                    annotation.values.add("value");
                    annotation.values.add("connection");
                }
            }
        }
        if (Boolean.getBoolean("mcloader.diag")) {
            LOGGER.info("[MCLoader/Compat] networking accessor bridged: " + node.name);
        }
    }

    /**
     * 消除 Fabric 的 {@code "Unknown addon"} 断言。
     *
     * <p>Fabric 原代码在 {@code ServerCommonPacketListenerImplMixin.handleCustomPayloadReceivedAsync}
     * 里假定：只要 {@code getAddon()} 不是 {@link ServerConfigurationNetworkAddon}，
     * 就一定是编程错误，直接 {@code throw new IllegalStateException("Unknown addon")}。
     * 注释写着 "Play should be handled in ServerGamePacketListenerImplMixin"。
     *
     * <p>NeoForge 把 play 阶段的 {@code handleCustomPayload} 也收敛到
     * {@code ServerCommonPacketListenerImpl} 上（再由它转给
     * {@code ServerGamePacketListenerImpl}），于是 play 阶段 addon 是
     * {@code ServerPlayNetworkAddon}，这个断言<b>必然</b>触发：
     * <pre>
     *   java.lang.IllegalStateException: Unknown addon
     *     at ServerCommonPacketListenerImpl.handler$...$handleCustomPayloadReceivedAsync
     *   [Netty Local IO #1/ERROR] Exception caught in connection   -> 连接被断开
     * </pre>
     * dual83 实测就是进世界后立刻被这条异常踢掉。
     *
     * <p>FFAPI 的处理是直接把这一行注释掉（{@code // throw new IllegalStateException(...)}）。
     * 这里做字节码等价改写，把 {@code athrow} 换成 {@code pop; return}：
     * <ul>
     *   <li>不删除任何指令、不新增跳转目标 —— 每个 offset 的 stackmap frame 完全不用动；</li>
     *   <li>栈形状在 {@code athrow} 处是 [IllegalStateException]，{@code pop} 后为空，
     *       与 {@code return}（void）匹配，也与 else 分支入口 frame 的"空栈"一致；</li>
     *   <li>语义等价于 FFAPI：不 cancel，交给 NeoForge 的
     *       {@code NetworkRegistry} 与 Fabric 的 {@code ServerGamePacketListenerImplMixin}
     *       继续处理这个 payload。</li>
     * </ul>
     * 注意不能用"删掉 new/dup/ldc/invokespecial/athrow"的写法：那会让 else 分支与
     * 后续合并点落到同一个 offset，产生两个重复的 stackmap frame。
     */
    private static void neutralizeUnknownAddonThrow(ClassNode node) {
        if (!"net/fabricmc/fabric/mixin/networking/ServerCommonPacketListenerImplMixin".equals(node.name)
                || node.methods == null) {
            return;
        }
        for (var method : node.methods) {
            if (!"handleCustomPayloadReceivedAsync".equals(method.name) || method.instructions == null) {
                continue;
            }
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() != org.objectweb.asm.Opcodes.ATHROW) {
                    continue;
                }
                // 只认这一处：前面必须是 new IllegalStateException / ldc "Unknown addon"
                var init = insn.getPrevious();
                var ldc = init == null ? null : init.getPrevious();
                var dup = ldc == null ? null : ldc.getPrevious();
                var alloc = dup == null ? null : dup.getPrevious();
                if (!(init instanceof org.objectweb.asm.tree.MethodInsnNode ctor)
                        || !(ldc instanceof org.objectweb.asm.tree.LdcInsnNode text)
                        || !(dup instanceof org.objectweb.asm.tree.InsnNode dupInsn)
                        || !(alloc instanceof org.objectweb.asm.tree.TypeInsnNode newInsn)) {
                    continue;
                }
                if (!"java/lang/IllegalStateException".equals(newInsn.desc)
                        || dupInsn.getOpcode() != org.objectweb.asm.Opcodes.DUP
                        || !"<init>".equals(ctor.name)
                        || !"Unknown addon".equals(text.cst)) {
                    continue;
                }
                var pop = new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.POP);
                method.instructions.set(insn, pop);
                method.instructions.insert(pop,
                        new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
                LOGGER.info("[MCLoader/Compat] neutralized 'Unknown addon' throw in "
                        + node.name + "#" + method.name + " (NeoForge play-phase addon)");
                return;
            }
        }
    }

    /**
     * GameRendererMixin 仍会调用 GuiRendererExtensions.fabric_onReady()，但该方法的
     * 原实现会把 Fabric renderer 塞进 NeoForge 的 pool map。PiP 注册已由
     * FabricPipBridge 接管，这里保留接口方法并把方法体改成 no-op。
     */
    private static void noopFabricPipOnReady(ClassNode node) {
        String mixin = "net/fabricmc/fabric/mixin/client/rendering/GuiRendererMixin";
        if (!mixin.equals(node.name) || node.methods == null) {
            return;
        }
        for (var method : node.methods) {
            if (!"fabric_onReady".equals(method.name)) {
                continue;
            }
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables.clear();
            method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
            method.maxStack = 0;
            if (Boolean.getBoolean("mcloader.diag")) {
                LOGGER.info("[MCLoader/Compat] no-op'd " + node.name + "#fabric_onReady");
            }
        }
    }
}
