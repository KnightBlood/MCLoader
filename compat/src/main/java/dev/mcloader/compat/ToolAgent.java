package dev.mcloader.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import dev.mcloader.compat.mixin.InjectionRemapTable;
import dev.mcloader.compat.mixin.MixinInjectionRewriter;

/**
 * 独立工具的 JVM 入口。
 *
 * <p>默认只在 system class path 上放一个带 ServiceLoader 文件的 jar；
 * 当 {@code -Dmcloader.dual=true} 时，额外向 {@code net.minecraft.server.Main.main}
 * 的 HEAD 织入一个调用，让 Fabric Loader 在 NeoForge TCL 就位后自行完成扫描与入口点调用。
 */
public final class ToolAgent {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    /**
     * 注入点重映射表：把 Fabric mixin 里因 NeoForge patch 而失效的 {@code @At} 目标，
     * 搬到语义等价的位置，而不是把整个 mixin 禁掉。
     *
     * <p>路径由 {@code -Dmcloader.mixinRemap=<file>} 指定，缺省不启用。
     */
    private static final InjectionRemapTable INJECTION_REMAP = loadInjectionRemap();

    /** 诊断开关。transform 是热路径，默认绝不输出。 */
    private static final boolean DIAG = Boolean.getBoolean("mcloader.diag");

    /** 供 log4j2 绑定后的补打日志用：remap 表规模（类加载期 slf4j 还是 NOP，消息会丢）。 */
    public static int remapRuleCount() {
        return INJECTION_REMAP.size();
    }

    private static InjectionRemapTable loadInjectionRemap() {
        // 优先级：显式 -Dmcloader.mixinRemap=<file> > jar 内置资源。
        //
        // 表已经打包进 jar（/mcloader-injection-remap.properties），正式启动不需要再传参数。
        // 保留 -D 覆盖是为了开发期方便：改表后不用重新打包，直接指向工作区里那份即可。
        String path = System.getProperty("mcloader.mixinRemap");
        if (path != null && !path.isBlank()) {
            try {
                var table = InjectionRemapTable.load(Path.of(path));
                LOGGER.info("[MCLoader/Compat] injection remap loaded from file: " + table.size() + " rule(s)");
                if (DIAG) {
                    for (String key : table.keys()) {
                        LOGGER.info("[MCLoader/Compat]   rule: " + key);
                    }
                }
                return table;
            } catch (Exception e) {
                LOGGER.info("[MCLoader/Compat] injection remap failed for '" + path + "': " + e
                        + " (falling back to bundled table)");
            }
        }
        // 内置资源：getResourceAsStream 从工具 jar 读，用的是类路径而不是文件系统路径，
        // 所以换机器/换目录都不用改配置。
        try (var in = ToolAgent.class.getResourceAsStream("/" + BUNDLED_REMAP_RESOURCE)) {
            if (in == null) {
                LOGGER.info("[MCLoader/Compat] injection remap: bundled resource '" + BUNDLED_REMAP_RESOURCE
                        + "' not found; running with an empty table (all @At remaps disabled)");
                return InjectionRemapTable.empty();
            }
            var table = InjectionRemapTable.load(in);
            LOGGER.info("[MCLoader/Compat] injection remap loaded from jar: " + table.size() + " rule(s)");
            if (DIAG) {
                for (String key : table.keys()) {
                    LOGGER.info("[MCLoader/Compat]   rule: " + key);
                }
            }
            return table;
        } catch (Exception e) {
            LOGGER.info("[MCLoader/Compat] injected remap (bundled) failed: " + e);
            return InjectionRemapTable.empty();
        }
    }

    /** jar 内路径（去掉开头的 {@code /}）。构建脚本从 {@code runtime/} 同步进来。 */
    public static final String BUNDLED_REMAP_RESOURCE = "mcloader-injection-remap.properties";

    private ToolAgent() {}

    /** premain/agentmain 保存的 {@link Instrumentation}，供模块开放等 JVM 层操作使用。 */
    private static volatile Instrumentation savedInstrumentation;

    private static void bridgeInstrumentation(Instrumentation instrumentation) {
        savedInstrumentation = instrumentation;
    }

    /**
     * 给 {@code classes} 所在的命名模块（如 Fabric API 的 {@code fabric.api._26._3}）
     * 对其包补 exports + opens（空目标集 = 对所有模块含 unnamed 开放）。Fabric API 的
     * {@code impl} 包不导出，桥接层用反射调它的公开方法会被 JPMS 拒绝；
     * {@code Module.addOpens} 只能由目标模块自己调用，agent 只能走
     * {@code Instrumentation.redefineModule}。
     */
    /** 已开放过的 module/pkg，去重（loot 表有几百个，逐个 redefineModule 既慢又刷屏）。 */
    private static final java.util.Set<String> OPENED_PACKAGES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void ensureModuleOpen(Class<?>... classes) {
        var instrumentation = savedInstrumentation;
        if (instrumentation == null) {
            return;
        }
        for (Class<?> clazz : classes) {
            Module module = clazz.getModule();
            if (!module.isNamed()) {
                continue;
            }
            String pkg = clazz.getPackageName();
            if (!OPENED_PACKAGES.add(module.getName() + "/" + pkg)) {
                continue;
            }
            // exports/opens 的目标：工具自身所在的 unnamed 模块（classpath）。
            // redefineModule 不接受空目标集，"对所有 unnamed 开放"只能逐个指定。
            Module toolModule = ToolAgent.class.getModule();
            try {
                instrumentation.redefineModule(
                        module,
                        Set.of(),
                        Map.of(pkg, Set.of(toolModule)),
                        Map.of(pkg, Set.of(toolModule)),
                        Set.of(),
                        Map.of());
                LOGGER.info("[MCLoader/Compat] module opened (exports+opens): "
                        + module.getName() + "/" + pkg);
            } catch (Exception e) {
                OPENED_PACKAGES.remove(module.getName() + "/" + pkg);
                LOGGER.info("[MCLoader/Compat] module open failed for " + module.getName()
                        + "/" + pkg + ": " + e);
            }
        }
    }

    /**
     * 给旧版 Fabric API 的 {@code EventFactory} 补上缺失的方法。
     *
     * <h2>为什么需要</h2>
     * ModMenu / Sodium / Iris 会把依赖打进 jar（jarjar），内嵌
     * {@code fabric-api-base-2.0.6}。那版的 {@code EventFactory} 方法表只有：
     * <pre>
     *   createArrayBacked(Class, Function)
     *   createArrayBacked(Class, T, Function)
     *   createWithPhases(Class, Function, Identifier...)
     *   getHandlerName / isProfilingEnabled / invalidate
     * </pre>
     * <b>没有 {@code create(Class)}、没有 {@code invoker}、没有 {@code invokerUntil}。</b>
     * 而主环境（Fabric API 0.169）里的 {@code ServerPlayerEvents} / 其它事件类
     * 直接调这些方法，于是 {@code NoSuchMethodError}，一串初始化器失败。
     *
     * <p>工具已在 {@link dev.mcloader.compat.dual.BundledLibArbiter} 剔除内嵌旧库，
     * 但只要还有任何路径把旧版放上 classpath，就得兜底。与其追路径，不如把方法补上。
     *
     * <h2>补什么、委托给谁</h2>
     * 全部委托给 app classloader 上的
     * {@link dev.mcloader.compat.dual.bridge.EventFactoryCreateCompat}，
     * 它用旧版自带的 {@code createArrayBacked} + 反射代理实现等价语义
     * （工具 jar 不能编译期引用 Fabric 的 Event 类型，helper 返回 Object，这里 CHECKCAST）。
     *
     * <p>已有方法原样保留，只补缺的。没有可补项时返回 {@code null}。
     */
    private static byte[] injectEventFactoryCreateCompat(byte[] classfileBuffer) {
        var reader = new ClassReader(classfileBuffer);
        var node = new ClassNode();
        reader.accept(node, 0);

        // 目标方法：描述符 -> (helper 方法名, helper 描述符, 泛型签名, 是否返回 Event)
        var specs = java.util.List.of(
                new Object[] {
                        "create",
                        "(Ljava/lang/Class;)Lnet/fabricmc/fabric/api/event/Event;",
                        "create",
                        "(Ljava/lang/Class;)Ljava/lang/Object;",
                        "<T:Ljava/lang/Object;>(Ljava/lang/Class<TT;>;)"
                                + "Lnet/fabricmc/fabric/api/event/Event<TT;>;",
                        Boolean.TRUE
                },
                new Object[] {
                        "create",
                        "(Ljava/lang/Class;Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;)"
                                + "Lnet/fabricmc/fabric/api/event/Event;",
                        "create",
                        "(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/Object;",
                        "<T:Ljava/lang/Object;>(Ljava/lang/Class<TT;>;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;)"
                                + "Lnet/fabricmc/fabric/api/event/Event<TT;>;",
                        Boolean.TRUE
                },
                new Object[] {
                        "create",
                        "(Ljava/lang/Class;Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Lnet/fabricmc/fabric/api/event/Event;",
                        "create",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                        "<T:Ljava/lang/Object;>(Ljava/lang/Class<TT;>;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Lnet/fabricmc/fabric/api/event/Event<TT;>;",
                        Boolean.TRUE
                },
                new Object[] {
                        "invoker",
                        "(Ljava/lang/Class;Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Ljava/util/function/Function;",
                        "invoker",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;)"
                                + "Ljava/util/function/Function;",
                        "<T:Ljava/lang/Object;>(Ljava/lang/Class<TT;>;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$Behavior;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Ljava/util/function/Function<[TT;TT;>;",
                        Boolean.FALSE
                },
                new Object[] {
                        "invokerUntil",
                        "(Ljava/lang/Class;Ljava/lang/Object;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Ljava/util/function/Function;",
                        "invokerUntil",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/function/Function;",
                        "<T:Ljava/lang/Object;>(Ljava/lang/Class<TT;>;Ljava/lang/Object;"
                                + "Lnet/fabricmc/fabric/api/event/EventFactory$ExceptionHandling;)"
                                + "Ljava/util/function/Function<[TT;TT;>;",
                        Boolean.FALSE
                });

        var injected = new java.util.ArrayList<String>();
        for (var spec : specs) {
            String name = (String) spec[0];
            String desc = (String) spec[1];
            String helperName = (String) spec[2];
            String helperDesc = (String) spec[3];
            String generic = (String) spec[4];
            boolean returnsEvent = (Boolean) spec[5];

            boolean exists = node.methods.stream()
                    .anyMatch(m -> name.equals(m.name) && desc.equals(m.desc));
            if (exists) {
                continue;
            }

            var mv = node.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, desc, generic, null);
            mv.visitCode();
            // 按描述符**逐个解析参数**再 ALOAD。
            // 不能逐字符扫：'Ljava/lang/Class;' 里面的字母会被当成基本类型，
            // 导致参数个数和槽位全错（实测生成出 aload_2 而不是 aload_3，
            // 触发 VerifyError: Bad local variable type）。
            int slots = 0;
            var params = desc.substring(1, desc.indexOf(')'));
            for (int i = 0; i < params.length(); i++) {
                char c = params.charAt(i);
                if (c == 'L') {
                    // 跳过整个 'L...;'
                    i = params.indexOf(';', i);
                    mv.visitVarInsn(Opcodes.ALOAD, slots);
                    slots += 1;
                } else if (c == '[') {
                    // 数组：跳到 '[' 之后的下一个类型起始，仍是一个引用槽
                    while (i + 1 < params.length() && params.charAt(i + 1) == '[') {
                        i++;
                    }
                    if (i + 1 < params.length() && params.charAt(i + 1) == 'L') {
                        i = params.indexOf(';', i);
                    } else {
                        i++;
                    }
                    mv.visitVarInsn(Opcodes.ALOAD, slots);
                    slots += 1;
                } else if (c == 'J' || c == 'D') {
                    slots += 2;
                } else {
                    slots += 1;
                }
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/bridge/EventFactoryCreateCompat",
                    helperName, helperDesc, false);
            if (returnsEvent) {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "net/fabricmc/fabric/api/event/Event");
            }
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(Math.max(1, slots), slots);
            mv.visitEnd();
            injected.add(name);
        }

        if (injected.isEmpty()) {
            return null;
        }
        LOGGER.info("[MCLoader/Compat] EventFactory missing methods injected: " + injected
                + " -> EventFactoryCreateCompat (2.0.6 bundled by some mod lacks them)");

        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 按重映射表改写 mixin 类的 {@code @At} 注解。
     *
     * @return 改写后的字节码；无需改写时返回 {@code null}（让原字节码原样通过）
     */
    private static byte[] tryRemapInjection(String className, byte[] classfileBuffer) {
        String dotted = className.replace('/', '.');
        // 工具自有 menu mixin（FFAPI 移植）加载探针：类被 defineClass 时必然经过这里
        if (DIAG && dotted.startsWith("dev.mcloader.compat.ffapi.menu.")) {
            LOGGER.info("[MCLoader/Compat] tool-owned menu mixin loaded: " + dotted);
        }
        if (!INJECTION_REMAP.affects(dotted)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classfileBuffer).accept(node, 0);
            List<String> log = new ArrayList<>();
            int changed = MixinInjectionRewriter.rewrite(node, INJECTION_REMAP, log);
            if (changed == 0) {
                return null;
            }
            if (DIAG) {
                for (String line : log) {
                    LOGGER.info("[MCLoader/Compat] injection remap: " + line);
                }
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        } catch (RuntimeException e) {
            if (DIAG) {
                LOGGER.info("[MCLoader/Compat] injection remap skipped for " + dotted + ": " + e);
            }
            return null;
        }
    }

    /** 在 GuiLayerManager.initModdedLayers 的 HEAD 把 Fabric HUD 注册灌进 NeoForge 事件。 */
    private static byte[] injectHudBridgeHook(byte[] classfileBuffer) {
        var reader = new ClassReader(classfileBuffer);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"initModdedLayers".equals(name) || !"()V".equals(descriptor)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/mcloader/compat/ffapi/hud/FabricHudBridge",
                                "install",
                                "(Ljava/lang/Object;)V",
                                false);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /** 把 Fabric HudElementRegistryImpl 的公开注册方法改为调用 NeoForge layer 桥。 */
    private static byte[] rewriteHudRegistry(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        String bridge = "dev/mcloader/compat/ffapi/hud/FabricHudBridge";
        boolean changed = false;
        for (var method : node.methods) {
            String bridgeDesc;
            switch (method.name) {
                case "addFirst", "addLast" -> bridgeDesc = "(Ljava/lang/Object;Ljava/lang/Object;)V";
                case "attachElementBefore", "attachElementAfter" ->
                        bridgeDesc = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V";
                case "removeElement" -> bridgeDesc = "(Ljava/lang/Object;)V";
                case "replaceElement" -> bridgeDesc = "(Ljava/lang/Object;Ljava/lang/Object;)V";
                default -> { continue; }
            }
            int args = bridgeDesc.startsWith("(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)") ? 3
                    : bridgeDesc.startsWith("(Ljava/lang/Object;Ljava/lang/Object;)") ? 2 : 1;
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables.clear();
            for (int i = 0; i < args; i++) {
                method.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, i));
            }
            method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
                    Opcodes.INVOKESTATIC, bridge, method.name, bridgeDesc, false));
            method.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** 在 NeoForge 构造 RegisterPictureInPictureRenderersEvent 之后插入 Fabric PiP 桥。 */
    private static byte[] injectPipBridgeHook(byte[] classfileBuffer) {
        var reader = new ClassReader(classfileBuffer);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"gatherPictureInPictureRenderers".equals(name)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean inserted;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDesc, boolean itf) {
                        if (!inserted
                                && opcode == Opcodes.INVOKESTATIC
                                && "net/neoforged/fml/ModLoader".equals(owner)
                                && "postEvent".equals(methodName)
                                && "(Lnet/neoforged/bus/api/Event;)Lnet/neoforged/bus/api/Event;".equals(methodDesc)) {
                            inserted = true;
                            // 此时栈顶就是新建的 RegisterPictureInPictureRenderersEvent。
                            super.visitInsn(Opcodes.DUP);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/ffapi/rendering/FabricPipBridge",
                                    "apply",
                                    "(Lnet/neoforged/neoforge/client/event/RegisterPictureInPictureRenderersEvent;)V",
                                    false);
                        }
                        super.visitMethodInsn(opcode, owner, methodName, methodDesc, itf);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 在 Minecraft(GameConfig) 构造器里 new Options 之前调用 Fabric client entrypoint。
     *
     * <p>这个点同时满足三个约束：Minecraft.instance 已赋值；Fabric 的
     * KeyMappingRegistryImpl 要求 options 仍为 null；GuiRenderer/GameRenderer 尚未
     * 初始化，RebornCore 的 PiP renderer 注册还来得及。放到构造器 TAIL 太晚
     * （GuiRenderer/GameOptions 已初始化），放到 GameData.postRegisterEvents 太早
     * （Minecraft.getInstance() 还是 null）。
     */
    private static byte[] injectClientEntrypointsHook(byte[] classfileBuffer) {
        var reader = new ClassReader(classfileBuffer);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name)
                        || !"(Lnet/minecraft/client/main/GameConfig;)V".equals(descriptor)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean inserted;

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (!inserted && opcode == Opcodes.NEW
                                && "net/minecraft/client/Options".equals(type)) {
                            inserted = true;
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/DualLoaderBootstrap",
                                    "invokeClientEntrypoints",
                                    "()V",
                                    false);
                        }
                        super.visitTypeInsn(opcode, type);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /** 把 Fabric networking impl 对 accessor 的调用改到 Mixin 侧重命名后的 getter。 */
    private static byte[] rewriteNetworkingAccessorCallers(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            for (var insn : method.instructions) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "getConnection".equals(call.name)) {
                    String ownerSimple = call.owner.substring(call.owner.lastIndexOf('/') + 1);
                    if ("ClientCommonPacketListenerImplAccessor".equals(ownerSimple)
                            || "ServerCommonPacketListenerImplAccessor".equals(ownerSimple)) {
                        call.name = "mcloader$getConnection";
                        changed = true;
                    }
                }
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 给 NeoForge 的 ClientCommonPacketListenerImpl 补上 Fabric networking 的 accessor 接口。
     *
     * <p>Fabric API 源码声明 {@code ClientCommonPacketListenerImplAccessor#getConnection()}，
     * 但 NeoForge 26.3 已经在目标类上提供了同名 public 方法，原 accessor mixin 再生成一遍
     * 就会触发 "cannot overwrite method ... because @Overwrite is required"。FFAPI 的源码级
     * 做法是删掉这个 accessor 并直接调用目标方法；这里不能重编译原 Fabric API jar，
     * 于是等价地在目标类上 implements 那个接口，由已有的 public getConnection() 满足方法表。
     * Fabric 的 ClientCommonNetworkAddon 等调用方继续按原接口 cast，不会 NoSuchMethodError。
     */
    private static byte[] addFabricNetworkingAccessorInterface(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        List<String> accessors = switch (node.name) {
            case "net/minecraft/client/multiplayer/ClientCommonPacketListenerImpl" ->
                    List.of("net/fabricmc/fabric/mixin/networking/client/accessor/ClientCommonPacketListenerImplAccessor");
            case "net/minecraft/server/network/ServerCommonPacketListenerImpl" -> List.of(
                    "net/fabricmc/fabric/mixin/networking/accessor/ServerCommonPacketListenerImplAccessor",
                    "net/fabricmc/fabric/mixin/recipe/sync/ServerCommonPacketListenerImplAccessor");
            default -> List.of();
        };
        boolean changed = false;
        for (String accessor : accessors) {
            if (!node.interfaces.contains(accessor)) {
                node.interfaces.add(accessor);
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 给 Fabric networking accessor 接口补一个 default 桥接方法。
     *
     * <p>MixinClassNodeBridge 把 accessor 方法改名为 mcloader$getConnection；Fabric impl
     * 的调用点也随之改写。但目标类是否真的被补上接口/生成方法可以受 classloader 时序影响，
     * 一旦缺失就会在进世界时抛 NoSuchMethodError。这里在接口本身提供 default 实现，
     * 内部转调 NeoForge 目标类原生就有的 public getConnection()，形成最终兜底。
     */
    private static byte[] addNetworkingAccessorDefaultBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        String simpleName = node.name.substring(node.name.lastIndexOf('/') + 1);
        boolean networkingAccessor = "ClientCommonPacketListenerImplAccessor".equals(simpleName)
                || "ServerCommonPacketListenerImplAccessor".equals(simpleName);
        if (!networkingAccessor) {
            return null;
        }
        String accessor = node.name;
        for (var method : node.methods) {
            if ("mcloader$getConnection".equals(method.name)) {
                return null;
            }
        }
        var bridge = new org.objectweb.asm.tree.MethodNode(
                Opcodes.ACC_PUBLIC,
                "mcloader$getConnection",
                "()Lnet/minecraft/network/Connection;",
                null,
                null);
        bridge.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        bridge.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                accessor,
                "getConnection",
                "()Lnet/minecraft/network/Connection;",
                true));
        bridge.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
        bridge.maxStack = 1;
        bridge.maxLocals = 1;
        node.methods.add(bridge);
        if (DIAG) {
            LOGGER.info("[MCLoader/Compat] added default networking accessor bridge on {}", accessor);
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 对齐 FFAPI AbstractChanneledNetworkAddon.createRegistrationPayload()：
     * Fabric 原实现把 RegistrationPayload 作为 minecraft:register 发出，但 NeoForge 26.3
     * 已用 MinecraftRegisterPayload / MinecraftUnregisterPayload 占用该 payload id，
     * 编码时强转失败。这里让该方法直接构造 NeoForge payload。
     */
    private static byte[] rewriteFabricRegistrationPayloads(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        String newDesc = "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;Ljava/util/Collection;)Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;";
        for (var method : node.methods) {
            if (!"createRegistrationPayload".equals(method.name)) {
                continue;
            }
            method.desc = newDesc;
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables.clear();

            var il = method.instructions;
            var notEmpty = new org.objectweb.asm.tree.LabelNode();
            var unregister = new org.objectweb.asm.tree.LabelNode();
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(
                    Opcodes.INVOKEINTERFACE, "java/util/Collection", "isEmpty", "()Z", true));
            il.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, notEmpty));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));

            il.add(notEmpty);
            il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
            il.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC,
                    "net/fabricmc/fabric/impl/networking/RegistrationPayload", "REGISTER",
                    "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;"));
            il.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IF_ACMPNE, unregister));
            il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW,
                    "net/neoforged/neoforge/network/payload/MinecraftRegisterPayload"));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
            il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, "java/util/Set"));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                    "net/neoforged/neoforge/network/payload/MinecraftRegisterPayload", "<init>",
                    "(Ljava/util/Set;)V", false));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));

            il.add(unregister);
            il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW,
                    "net/neoforged/neoforge/network/payload/MinecraftUnregisterPayload"));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
            il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, "java/util/Set"));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                    "net/neoforged/neoforge/network/payload/MinecraftUnregisterPayload", "<init>",
                    "(Ljava/util/Set;)V", false));
            il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
            method.maxStack = 4;
            method.maxLocals = 3;
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 同步改调用方的 createRegistrationPayload 方法描述符。
     *
     * <p>注意：只改 INVOKEVIRTUAL 的描述符是不够的。调用点都是
     * {@code RegistrationPayload payload = createRegistrationPayload(...)}，
     * 局部变量槽 1 的静态类型写在 StackMapTable 里（例如
     * {@code append_frame(@21, Object[#123])}）。描述符改成返回 CustomPacketPayload 后，
     * 字节码把 CustomPacketPayload 存进槽 1，而栈映射帧仍声明 RegistrationPayload，
     * JVM 会直接抛
     * {@code VerifyError: Inconsistent stackmap frames at branch target}，
     * 并且这个 VerifyError 会以 ExceptionInInitializerError 的形式把
     * {@code CommonRegisterPayload.<clinit>} 一起带崩（它引用
     * AbstractChanneledNetworkAddon.MAX_CHANNELS，触发本类校验）。
     * 所以改完描述符必须把同方法内的帧类型一并换掉。
     */
    private static byte[] rewriteRegistrationPayloadCallers(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        String oldDesc = "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;Ljava/util/Collection;)Lnet/fabricmc/fabric/impl/networking/RegistrationPayload;";
        String newDesc = "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;Ljava/util/Collection;)Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;";
        for (var method : node.methods) {
            boolean methodChanged = false;
            for (var insn : method.instructions) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "createRegistrationPayload".equals(call.name)
                        && oldDesc.equals(call.desc)) {
                    call.desc = newDesc;
                    methodChanged = true;
                }
            }
            if (methodChanged) {
                // 只改命中调用点的方法的帧：handle() 等方法里合法的
                // RegistrationPayload 局部变量不能被误改。
                retypeFrames(method.instructions,
                        "net/fabricmc/fabric/impl/networking/RegistrationPayload",
                        "net/minecraft/network/protocol/common/custom/CustomPacketPayload");
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** 把 InsnList 里所有 StackMapTable 帧中出现的类型名 from 换成 to。 */
    private static void retypeFrames(org.objectweb.asm.tree.InsnList instructions, String from, String to) {
        for (var insn : instructions) {
            if (!(insn instanceof org.objectweb.asm.tree.FrameNode frame)) {
                continue;
            }
            if (frame.local != null) {
                for (int i = 0; i < frame.local.size(); i++) {
                    if (from.equals(frame.local.get(i))) {
                        frame.local.set(i, to);
                    }
                }
            }
            if (frame.stack != null) {
                for (int i = 0; i < frame.stack.size(); i++) {
                    if (from.equals(frame.stack.get(i))) {
                        frame.stack.set(i, to);
                    }
                }
            }
        }
    }

    /**
     * 入站方向对齐 FFAPI。
     *
     * <p>Fabric 的 {@code AbstractChanneledNetworkAddon.handle()} 只认
     * {@code payload instanceof RegistrationPayload}。但 NeoForge 26.3 已经把
     * {@code minecraft:register} / {@code minecraft:unregister} 注册成
     * {@code MinecraftRegisterPayload} / {@code MinecraftUnregisterPayload}，
     * 入站解码出来的是 NeoForge 类型，Fabric 的 instanceof 永远不成立，
     * 结果双方的 {@code sendableChannels} 都收不到对端频道列表，
     * {@code ClientPlayNetworking.canSend(...)} 会一直返回 false。
     *
     * <p>做法：给 AbstractChanneledNetworkAddon 加一个
     * {@code mcloader$handleRegistration} 辅助方法（把 NeoForge payload 转成
     * RegistrationPayload 后交给原有的 receiveRegistration），
     * 再在 handle() 开头插入一小段前置判断。命中时返回 false（与 FFAPI 一致：
     * 让 payload 继续传给 NeoForge 自己的处理器）。
     */
    private static byte[] addRegistrationHandleBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);

        org.objectweb.asm.tree.MethodNode handle = null;
        for (var method : node.methods) {
            if ("handle".equals(method.name)
                    && "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)Z".equals(method.desc)) {
                handle = method;
                break;
            }
            if ("mcloader$handleRegistration".equals(method.name)) {
                return null;
            }
        }
        if (handle == null) {
            return null;
        }

        String self = node.name;
        String payloadDesc = "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;";
        String regPayload = "net/fabricmc/fabric/impl/networking/RegistrationPayload";
        String registerPayload = "net/neoforged/neoforge/network/payload/MinecraftRegisterPayload";
        String unregisterPayload = "net/neoforged/neoforge/network/payload/MinecraftUnregisterPayload";

        // ---- 1) 生成辅助方法 mcloader$handleRegistration(CustomPacketPayload)Z ----
        var helper = new org.objectweb.asm.tree.MethodNode(
                Opcodes.ACC_PUBLIC, "mcloader$handleRegistration", "(L" + "net/minecraft/network/protocol/common/custom/CustomPacketPayload;)Z",
                null, null);
        var il = helper.instructions;
        var notRegister = new org.objectweb.asm.tree.LabelNode();
        var notUnregister = new org.objectweb.asm.tree.LabelNode();
        var afterRegisterCheck = new org.objectweb.asm.tree.LabelNode();
        var afterUnregisterCheck = new org.objectweb.asm.tree.LabelNode();

        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.INSTANCEOF, registerPayload));
        il.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, notRegister));

        il.add(afterRegisterCheck);
        il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, regPayload));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
        il.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, regPayload, "REGISTER",
                "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;"));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/util/ArrayList"));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, registerPayload));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, registerPayload,
                "newChannels", "()Ljava/util/Set;", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/ArrayList",
                "<init>", "(Ljava/util/Collection;)V", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, regPayload,
                "<init>",
                "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;Ljava/util/List;)V", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, self,
                "receiveRegistration", "(ZL" + regPayload + ";)V", false));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));

        il.add(notRegister);
        il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.INSTANCEOF, unregisterPayload));
        il.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, notUnregister));

        il.add(afterUnregisterCheck);
        il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, regPayload));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
        il.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, regPayload, "UNREGISTER",
                "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;"));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/util/ArrayList"));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, unregisterPayload));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, unregisterPayload,
                "forgottenChannels", "()Ljava/util/Set;", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/ArrayList",
                "<init>", "(Ljava/util/Collection;)V", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, regPayload,
                "<init>",
                "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;Ljava/util/List;)V", false));
        il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, self,
                "receiveRegistration", "(ZL" + regPayload + ";)V", false));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));

        il.add(notUnregister);
        il.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
        il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
        helper.maxStack = 10;
        helper.maxLocals = 2;
        node.methods.add(helper);

        // ---- 2) 在 handle() 开头插入前置判断 ----
        var prologue = new org.objectweb.asm.tree.InsnList();
        var continueAt = new org.objectweb.asm.tree.LabelNode();
        prologue.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        prologue.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        prologue.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, self,
                "mcloader$handleRegistration", "(" + payloadDesc + ")Z", false));
        prologue.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, continueAt));
        prologue.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
        prologue.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
        prologue.add(continueAt);
        prologue.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        handle.instructions.insert(prologue);
        if (handle.maxStack < 3) {
            handle.maxStack = 3;
        }

        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * Fabric 的 PayloadTypeRegistryImpl 每注册一个 payload 类型，就把 id 记到
     * {@link dev.mcloader.compat.dual.FabricPayloadGate}，供 NeoForge 的
     * checkPacket 放行使用。见 FabricPayloadGate 类注释。
     */
    private static byte[] recordFabricPayloadIds(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            boolean isRegister = "register".equals(method.name) || "registerLarge".equals(method.name);
            if (!isRegister) {
                continue;
            }
            var args = org.objectweb.asm.Type.getArgumentTypes(method.desc);
            if (args.length < 2
                    || !"Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;"
                            .equals(args[0].getDescriptor())) {
                continue;
            }
            var il = new org.objectweb.asm.tree.InsnList();
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "net/minecraft/network/protocol/common/custom/CustomPacketPayload$Type",
                    "id", "()Lnet/minecraft/resources/Identifier;", false));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "net/minecraft/resources/Identifier", "toString", "()Ljava/lang/String;", false));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/FabricPayloadGate", "record", "(Ljava/lang/String;)V", false));
            method.instructions.insert(il);
            if (method.maxStack < 1) {
                method.maxStack = 1;
            }
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 放宽 NeoForge 的 payload 通道检查：Fabric 注册过的 payload 视为"通道已存在"。
     *
     * <p>注入方式是把 {@code NetworkRegistry.hasChannel(Connection, ConnectionProtocol,
     * Identifier)} 末尾那条 {@code Set.contains(id)} 换成
     * {@code FabricPayloadGate.knownOrContains(Set, id)}。
     *
     * <p>为什么不做分支注入：第一次尝试是在 {@code checkPacket} 里插入
     * {@code if (allow) return;}，分支目标处必须补栈映射帧，而那段代码前面刚
     * {@code astore_3} 新增了局部变量槽，写 F_SAME 会被 JVM 判成
     * {@code VerifyError: Bad local variable type (locals[3] is top)}。
     * 换成"替换一次方法调用"，栈形状 2 入 1 出完全一致，不需要任何帧。
     */
    private static byte[] relaxNeoForgePayloadGate(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"hasChannel".equals(method.name)
                    || !"(Lnet/minecraft/network/Connection;Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/resources/Identifier;)Z"
                            .equals(method.desc)) {
                continue;
            }
            org.objectweb.asm.tree.MethodInsnNode lastContains = null;
            for (var insn : method.instructions) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "contains".equals(call.name)
                        && "java/util/Set".equals(call.owner)
                        && "(Ljava/lang/Object;)Z".equals(call.desc)) {
                    lastContains = call;
                }
            }
            if (lastContains == null) {
                continue;
            }
            var bridge = new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/FabricPayloadGate", "knownOrContains",
                    "(Ljava/util/Set;Ljava/lang/Object;)Z", false);
            method.instructions.set(lastContains, bridge);
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 给 vanilla 的两个 custom_payload 封包的 codec 装上 Fabric 的
     * {@code customPayloadTypeProvider}。
     *
     * <p>注入点是 {@code <clinit>} 里每次 {@code CustomPacketPayload.codec(...)} 返回之后：
     * <pre>
     *   INVOKESTATIC CustomPacketPayload.codec(...)   // 栈上是 codec 实例
     *   DUP
     *   LDC "CLIENTBOUND_PLAY"
     *   INVOKESTATIC FabricPayloadCodecs.install(Object, String)
     * </pre>
     * 栈形状 1 入 1 出保持不变，没有分支，所以不需要栈映射帧。
     *
     * <p>为什么不能在 {@code findCodec(id)} 里按 id 全局查：同一个 id 在
     * serverbound/configuration、clientbound/configuration、clientbound/play
     * 三个注册表里对应三个不同的 payload 类，按 id 查会串方向
     * （实测把 serverbound 的 accepted_attachments 用 clientbound 的 codec 编码，
     * 报 "Can't encode ... expected ClientboundRequestAcceptedAttachmentsPayload"）。
     */
    private static byte[] installFabricPayloadProviders(byte[] classfileBuffer, String[] directions) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"<clinit>".equals(method.name)) {
                continue;
            }
            int index = 0;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)
                        || !"codec".equals(call.name)
                        || !"net/minecraft/network/protocol/common/custom/CustomPacketPayload".equals(call.owner)
                        || !call.desc.startsWith("(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;")) {
                    continue;
                }
                // NeoForge 的 patched 版把 codec(...) 扩成了
                // (FallbackProvider, List, ConnectionProtocol, PacketFlow)，
                // 所以 Fabric 自己的 @WrapOperation（只匹配两参版本）根本没织上——
                // 这就是 provider 一直是 null 的真正原因。
                // 既然 patched 版把协议和方向直接写在调用前，就直接读出来，
                // 不用再猜方向。
                String direction = protocolAndFlowBefore(call);
                if (direction == null) {
                    if (index >= directions.length) {
                        break;
                    }
                    direction = directions[index];
                }
                var il = new org.objectweb.asm.tree.InsnList();
                il.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                il.add(new org.objectweb.asm.tree.LdcInsnNode(direction));
                il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                        "dev/mcloader/compat/dual/FabricPayloadCodecs", "install",
                        "(Ljava/lang/Object;Ljava/lang/String;)V", false));
                method.instructions.insert(call, il);
                index++;
                changed = true;
            }
            if (changed && method.maxStack < 3) {
                method.maxStack = 3;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 从 codec(...) 调用前最近的 getstatic 里读出协议与方向，
     * 拼成 {@code CLIENTBOUND_PLAY} 这种形式。vanilla 版没有这两个参数，返回 null。
     */
    private static String protocolAndFlowBefore(org.objectweb.asm.tree.AbstractInsnNode call) {
        String protocol = null;
        String flow = null;
        var cursor = call.getPrevious();
        for (int i = 0; i < 12 && cursor != null; i++, cursor = cursor.getPrevious()) {
            if (cursor instanceof org.objectweb.asm.tree.FieldInsnNode field
                    && field.getOpcode() == Opcodes.GETSTATIC) {
                if ("net/minecraft/network/ConnectionProtocol".equals(field.owner)) {
                    protocol = field.name;
                } else if ("net/minecraft/network/protocol/PacketFlow".equals(field.owner)) {
                    flow = field.name;
                }
            }
        }
        if (protocol == null || flow == null) {
            return null;
        }
        return flow + "_" + protocol;
    }

    /** 在 MinecraftServer#tickServer 入口挂一次性注册表统计。 */
    private static byte[] injectRegistryDump(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"tickServer".equals(method.name)
                    || !"(Ljava/util/function/BooleanSupplier;)V".equals(method.desc)) {
                continue;
            }
            var il = new org.objectweb.asm.tree.InsnList();
            il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            il.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/RegistryDump", "onServerTick",
                    "(Ljava/lang/Object;)V", false));
            method.instructions.insert(il);
            if (method.maxStack < 1) {
                method.maxStack = 1;
            }
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 把 Fabric 的 {@code CommonPacketsImpl.init()} 置空，对齐 FFAPI。
     *
     * <p>Fabric 原版在 init() 里注册 {@code c:version} / {@code c:register} 两个
     * "common packet" payload，并挂一个 CONFIGURE 监听器去加
     * {@code CommonVersionConfigurationTask} / {@code CommonRegisterConfigurationTask}。
     *
     * <p>但 NeoForge 26.3 已经用<em>同样的 id</em>、<em>不同的类</em>做同一件事：
     * {@code net.neoforged.neoforge.network.payload.CommonVersionPayload} 对
     * {@code net.fabricmc.fabric.impl.networking.CommonVersionPayload}。两个同名不同包，
     * 谁先抢到 codec 谁就把对方的 payload 编码崩掉
     * （{@code ClassCastException: CommonVersionPayload cannot be cast to CommonVersionPayload}）。
     *
     * <p>FFAPI（Forgified Fabric API）的做法就是 {@code init()} 空实现，把这段协商
     * 完全交给 NeoForge。这里照做——不是禁用功能，而是改用 NeoForge 的等价实现。
     */
    private static byte[] emptyCommonPacketsInit(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"init".equals(method.name) || !"()V".equals(method.desc)) {
                continue;
            }
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables.clear();
            method.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
            method.maxStack = 0;
            method.maxLocals = 0;
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 删掉 {@code ClientNetworkingImpl.clientInit()} 里给 {@code c:version} /
     * {@code c:register} 挂全局 receiver 的两段代码，对齐 FFAPI。
     *
     * <p>{@link #emptyCommonPacketsInit} 把 {@code CommonPacketsImpl.init()} 置空后，这两个
     * payload 类型不再注册进 {@code PayloadTypeRegistry}；但 Fabric 原版的 clientInit 仍然要
     * {@code ClientConfigurationNetworking.registerGlobalReceiver(CommonVersionPayload.TYPE, ...)}，
     * 于是 {@code GlobalReceiverRegistry.assertPayloadType} 抛
     * {@code IllegalArgumentException: Cannot register handler as no payload type has been
     * registered with name "c:version" for CLIENTBOUND CONFIGURATION}。
     *
     * <p>FFAPI 的答案就是把这 40 行连同 {@code handleVersionPacket} 一起删掉
     * （见 {@code vendor/ffapi/.../impl/networking/client/ClientNetworkingImpl.java}，
     * 它的 {@code clientInit} 只剩两个 DISCONNECT 监听器）。字节码层面每段是定长 4 条指令、
     * 线性无分支：
     * <pre>
     *   GETSTATIC  CommonVersionPayload.TYPE
     *   INVOKEDYNAMIC receive()L...ClientConfigurationNetworking$ConfigurationPayloadHandler;
     *   INVOKESTATIC ClientConfigurationNetworking.registerGlobalReceiver(...)Z
     *   POP
     * </pre>
     * 整段删掉后栈形状不变，也没有跳转目标落在删除区间内，所以不需要动栈映射帧
     * （对比 {@link #relaxNeoForgePayloadGate} 注释里记录的帧陷阱）。
     *
     * <p>顺带的好处：不再触发 {@code CommonRegisterPayload.<clinit>}——它引用
     * {@code AbstractChanneledNetworkAddon.MAX_CHANNELS}，曾因帧校验失败连带炸出
     * {@code NoClassDefFoundError: Could not initialize class ...CommonRegisterPayload}。
     */
    private static byte[] dropCommonPacketReceivers(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"clientInit".equals(method.name) || !"()V".equals(method.desc)) {
                continue;
            }
            var doomed = new ArrayList<org.objectweb.asm.tree.AbstractInsnNode>();
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)
                        || !"registerGlobalReceiver".equals(call.name)
                        || !"net/fabricmc/fabric/api/client/networking/v1/ClientConfigurationNetworking"
                                .equals(call.owner)) {
                    continue;
                }
                var dyn = call.getPrevious();
                var pushType = dyn == null ? null : dyn.getPrevious();
                if (!(dyn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode)
                        || !(pushType instanceof org.objectweb.asm.tree.FieldInsnNode field)
                        || !"TYPE".equals(field.name)) {
                    continue;
                }
                if (!"net/fabricmc/fabric/impl/networking/CommonVersionPayload".equals(field.owner)
                        && !"net/fabricmc/fabric/impl/networking/CommonRegisterPayload".equals(field.owner)) {
                    continue;
                }
                doomed.add(pushType);
                doomed.add(dyn);
                doomed.add(call);
                var after = call.getNext();
                if (after != null && after.getOpcode() == Opcodes.POP) {
                    doomed.add(after);
                }
            }
            if (doomed.isEmpty()) {
                continue;
            }
            for (var insn : doomed) {
                method.instructions.remove(insn);
            }
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 删掉 Fabric {@code ServerGamePacketListenerImplMixin#onPickItemFromBlock}。
     *
     * <p>它的 {@code @WrapOperation} 挂在
     * {@code BlockState.getCloneItemStack(LevelReader, BlockPos, boolean)} 上，而 NeoForge
     * 把这个方法 patch 成了 {@code getCloneItemStack(BlockPos, LevelReader, boolean, Player)}
     * —— 参数顺序变了还多一个 Player。描述符对不上，Mixin 报
     * {@code Critical injection failure: ... (0/1) succeeded. Scanned 0 target(s)}，
     * 整个 {@code ServerGamePacketListenerImpl} 加载失败，玩家一 spawn 就崩在
     * {@code PlayerList.placeNewPlayer}。
     *
     * <p>只删这一个方法，不碰同一个 mixin 里的 {@code onPickItemFromEntity}
     * （{@code Entity.getPickResult()} 签名没变，能正常织上）和 {@code handleInteract}。
     * 被删掉的功能由 {@link #injectPickItemBridge} + {@code FabricPickItemBridge}
     * 在 patched 类上等价补回，不是禁用。
     */
    private static byte[] dropFabricPickItemBlockHandler(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = node.methods.removeIf(m -> "onPickItemFromBlock".equals(m.name));
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 在 patched 的 {@code ServerGamePacketListenerImpl#handlePickItemFromBlock} 里补回
     * Fabric 的 {@code PlayerPickItemEvents.BLOCK}。
     *
     * <p>注入点：{@code BlockState.getCloneItemStack(...)} 的返回值刚落到局部变量之后。
     * <pre>
     *   INVOKEVIRTUAL getCloneItemStack(BlockPos, LevelReader, Z, Player)ItemStack
     *   ASTORE 6                      // 原版结果
     *   &lt;-- 这里插入 --&gt;
     *   ALOAD 0                       // listener（tryPickItem 的接收者）
     *   ALOAD 0; GETFIELD player
     *   ALOAD 3                       // pos
     *   ALOAD 4                       // state
     *   ILOAD 5                       // includeData
     *   ALOAD 6                       // 原版结果
     *   INVOKESTATIC FabricPickItemBridge.override(...)Object
     *   CHECKCAST ItemStack
     *   ASTORE 6
     * </pre>
     * 栈 6 入 1 出再 CHECKCAST 落地，形状对称，没有分支，不需要栈映射帧。
     *
     * <p>{@code CHECKCAST} 不能省：桥方法为了编译期不依赖 {@code net.minecraft.*}
     * 返回 {@code Object}，而 {@code ASTORE 6} 那个槽位在原方法里被验证器当作
     * {@code ItemStack}，少了这条转换就是 {@code VerifyError}。
     */
    private static byte[] injectPickItemBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"handlePickItemFromBlock".equals(method.name)) {
                continue;
            }
            org.objectweb.asm.tree.MethodInsnNode cloneCall = null;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "getCloneItemStack".equals(call.name)
                        && "net/minecraft/world/level/block/state/BlockState".equals(call.owner)) {
                    cloneCall = call;
                    break;
                }
            }
            if (cloneCall == null) {
                continue;
            }
            var store = cloneCall.getNext();
            if (!(store instanceof org.objectweb.asm.tree.VarInsnNode slotInsn)
                    || slotInsn.getOpcode() != Opcodes.ASTORE) {
                continue;
            }
            int slot = slotInsn.var;
            var hook = new org.objectweb.asm.tree.InsnList();
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                    "net/minecraft/server/network/ServerGamePacketListenerImpl",
                    "player", "Lnet/minecraft/server/level/ServerPlayer;"));
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 3)); // pos
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 4)); // state
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 5)); // includeData
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, slot));
            hook.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/FabricPickItemBridge", "override",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            + "ZLjava/lang/Object;)Ljava/lang/Object;",
                    false));
            hook.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST,
                    "net/minecraft/world/item/ItemStack"));
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, slot));
            method.instructions.insert(store, hook);
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 在 patched 的 {@code MultiPlayerGameMode#sameDestroyTarget} 里补回 Fabric 的
     * {@code FabricItem#allowContinuingBlockBreaking}。
     *
     * <p>NeoForge 把 vanilla 的
     * {@code ItemStack.isSameItemSameComponents(destroyingItem, stack)} 换成了
     * {@code !destroyingItem.shouldCauseBlockBreakReset(stack)}，于是 Fabric 那个
     * {@code @Redirect} 扫不到目标。两者<b>极性相反</b>，不能简单换 target ——
     * 见 {@code FabricBlockBreakingBridge} 的类注释。
     *
     * <p>注入点：{@code shouldCauseBlockBreakReset} 调用之后、{@code IFNE} 之前。
     * 栈 1 进 1 出，复用原有跳转目标，不需要补帧。
     */
    /**
     * 把 Fabric 的流体 overlay 透明块判定接进 {@code FluidRenderer#tesselate}。
     *
     * <p>Fabric 原 mixin 用 MixinExtras 表达式抓 vanilla 的
     * {@code block instanceof HalfTransparentBlock}；NeoForge 26.3 把这段判定
     * 换成了 {@code BlockState.shouldDisplayFluidOverlay(...)Z}，
     * 表达式匹配不到 → {@code Scanned 0 target(s)} → {@code FluidRenderer} 加载失败
     * （dual87 实测，渲染线程 FATAL）。
     *
     * <p>这里把这次 {@code INVOKEVIRTUAL} 换成等价的 {@code INVOKESTATIC} 桥：
     * 接收者变成桥的第一个参数，其余三个形参原样透传。栈形状完全一致
     * （4 个引用进、1 个 boolean 出），不新增跳转目标，stackmap frame 不动。
     */
    private static byte[] injectFluidOverlayBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"tesselate".equals(method.name)) {
                continue;
            }
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)
                        || call.getOpcode() != Opcodes.INVOKEVIRTUAL
                        || !"shouldDisplayFluidOverlay".equals(call.name)
                        || !"net/minecraft/world/level/block/state/BlockState".equals(call.owner)) {
                    continue;
                }
                call.owner = "dev/mcloader/compat/dual/FabricFluidOverlayBridge";
                call.name = "shouldDisplayFluidOverlay";
                call.desc = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Z";
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.itf = false;
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 修掉 {@code LivingEntity} 上"私有 self() 遮蔽接口 default"的问题。
     *
     * <p>背景（dual86/dual89 进世界后第一条实体 tick 必崩）：
     * <pre>
     *   AbstractMethodError: Receiver class ...Cod does not define or inherit an
     *   implementation of the resolved method 'LivingEntity self()'
     *   of interface ILivingEntityExtension
     *     at ILivingEntityExtension.canDrownInFluidType(ILivingEntityExtension.java:55)
     * </pre>
     *
     * <p><b>真正的根因（靠 diag-classes 字节码转储确认，不是猜的）</b>：
     * Fabric 的 {@code fabric-entity-events-v1} 里
     * {@code mixin.entity.event.effect.LivingEntityMixin} 声明了一个
     * <pre>
     *   private LivingEntity self() { return (LivingEntity) (Object) this; }
     * </pre>
     * Mixin 会把 mixin 类的所有方法（含 private）合并进目标类，
     * 于是运行时 {@code LivingEntity} 上多出一个 <b>private</b> 的
     * {@code self()()LLivingEntity;}。而 NeoForge 的
     * {@code ILivingEntityExtension} 也声明了同签名的 {@code public default self()}。
     *
     * <p>纯 Fabric 环境里没有 {@code ILivingEntityExtension}，所以不会冲突；
     * 双加载器下两者撞在一起，JVM 的
     * {@code lookup_instance_method_in_klasses(..., Klass::find_private)}
     * 会优先命中父类链上的 private 方法，而 private 方法不能作为
     * {@code invokeinterface} 的实现 → {@code AbstractMethodError}。
     * （反射 {@code getMethod} 走的是接口 default，所以诊断看起来"一切正常"，
     * 这也是 dual87 被误导的原因。）
     *
     * <p><b>修法（桥接，不是 DROP）</b>：把那个 {@code private self()} 提升为
     * {@code public}。方法体完全不动（本来就是 {@code aload_0; areturn}），
     * 语义与 NeoForge 的 default 逐字节等价，只是让它成为合法的接口实现。
     * 若目标类上压根没有 {@code self()}（例如上游将来删掉了这个私有 helper），
     * 则补一个等价的具体方法。
     *
     * <p>所有 {@code ILivingEntityExtension} 的 default 方法内部都靠
     * {@code self()}，修好这一个，{@code canSwimInFluidType} /
     * {@code jumpInFluid} / {@code sinkInFluid} / {@code canDrownInFluidType} /
     * {@code moveInFluid} / {@code onDamageTaken} 一并恢复。
     */
    private static byte[] fixLivingEntitySelfShadow(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        org.objectweb.asm.tree.MethodNode self = null;
        for (var method : node.methods) {
            if ("self".equals(method.name) && SELF_DESC.equals(method.desc)) {
                self = method;
                break;
            }
        }
        if (self != null) {
            if ((self.access & Opcodes.ACC_PUBLIC) != 0) {
                return null; // 已经是 public，无需改写（幂等）
            }
            self.access = (self.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                    | Opcodes.ACC_PUBLIC;
        } else {
            // 上游将来若删掉这个私有 helper，就补一个语义等价的具体实现
            self = new org.objectweb.asm.tree.MethodNode(
                    Opcodes.ACC_PUBLIC, "self", SELF_DESC, null, null);
            self.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            self.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
            self.maxStack = 1;
            self.maxLocals = 1;
            node.methods.add(self);
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** {@code ILivingEntityExtension.self()} 的描述符。 */
    private static final String SELF_DESC = "()Lnet/minecraft/world/entity/LivingEntity;";

    /**
     * 把 {@code CommonHooks.getVanillaFluidType} 末尾的
     * {@code throw new RuntimeException("Mod fluids must override getFluidType.")}
     * 换成 {@code return FabricFluidTypeBridge.getOrCreate(fluid);}。
     *
     * <p>对齐 FFAPI 的 {@code ffapi-fluid-types} 模块：
     * <pre>
     *   &#64;Inject(method = "getVanillaFluidType",
     *           at = &#64;At(value = "NEW", target = "java/lang/RuntimeException"),
     *           cancellable = true)
     * </pre>
     * FFAPI 用 mixin 在 {@code NEW} 处插回调；我们没有 mixin 环境可用，
     * 但字节码形态等价：把
     * <pre>
     *   123: new RuntimeException
     *   126: dup
     *   127: ldc "Mod fluids must override getFluidType."
     *   130: invokespecial RuntimeException.&lt;init&gt;(String)V
     *   133: athrow
     * </pre>
     * 原地换成
     * <pre>
     *   123: aload_0                                   // Fluid fluid
     *        invokestatic FabricFluidTypeBridge.getOrCreate(Object)Object
     *        checkcast FluidType
     *        areturn
     * </pre>
     *
     * <p>帧安全：被替换的块起始处本来就有 stackmap frame（{@code ifeq 123} 的跳转目标，
     * 栈为空），我们保持栈为空入、以 {@code areturn} 收尾，与原来的 {@code athrow}
     * 同为终止指令，因此<b>不需要重算任何 frame</b>，也不用改跳转。
     */
    private static byte[] injectFluidTypeBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        var target = findMethod(node, "getVanillaFluidType");
        if (target == null) {
            return null;
        }
        var insns = target.instructions;
        for (var insn = insns.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof org.objectweb.asm.tree.TypeInsnNode alloc)
                    || alloc.getOpcode() != Opcodes.NEW
                    || !"java/lang/RuntimeException".equals(alloc.desc)) {
                continue;
            }
            var dup = insn.getNext();
            var ldc = dup == null ? null : dup.getNext();
            var ctor = ldc == null ? null : ldc.getNext();
            var athrow = ctor == null ? null : ctor.getNext();
            if (!(dup instanceof org.objectweb.asm.tree.InsnNode)
                    || dup.getOpcode() != Opcodes.DUP
                    || !(ldc instanceof org.objectweb.asm.tree.LdcInsnNode ldcNode)
                    || !"Mod fluids must override getFluidType.".equals(ldcNode.cst)
                    || !(ctor instanceof org.objectweb.asm.tree.MethodInsnNode ctorNode)
                    || ctorNode.getOpcode() != Opcodes.INVOKESPECIAL
                    || !"java/lang/RuntimeException".equals(ctorNode.owner)
                    || !"<init>".equals(ctorNode.name)
                    || !"(Ljava/lang/String;)V".equals(ctorNode.desc)
                    || !(athrow instanceof org.objectweb.asm.tree.InsnNode)
                    || athrow.getOpcode() != Opcodes.ATHROW) {
                return null; // 形态不符就别动，宁可继续抛异常也不要写出坏字节码
            }
            insns.set(alloc, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            insns.set(dup, new org.objectweb.asm.tree.MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/FabricFluidTypeBridge",
                    "getOrCreate",
                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                    false));
            insns.set(ldc, new org.objectweb.asm.tree.TypeInsnNode(
                    Opcodes.CHECKCAST, "net/neoforged/neoforge/fluids/FluidType"));
            insns.set(ctor, new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
            insns.remove(athrow);

            var writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        }
        return null;
    }

    /**
     * 把 Fabric 直接注册进 {@code CREATIVE_MODE_TAB} 的标签页补进 NeoForge 的排序列表。
     *
     * <p>问题：{@code CreativeModeInventoryScreen} 的分页来自
     * {@code CreativeModeTabRegistry.getSortedCreativeModeTabs()}，而那个列表由 NeoForge
     * 自己在 {@code sortTabs()} 里填。Fabric mod 绕过
     * {@code RegisterCreativeModeTabsEvent} 直接写注册表，标签页就永远进不去，
     * 分页里没有它 → 界面上"找不到"（dual94 实测：techreborn:item_group 有 752 个物品、
     * shouldDisplay=true，却不在 pages 里）。
     *
     * <p>改法只动 {@code getSortedCreativeModeTabs()} 的那一条 {@code ARETURN}：
     * <pre>
     *   ...  list                       // NeoForge 的不可变视图
     *   ldc  CreativeModeTabRegistry.class
     *   invokevirtual Class.getClassLoader()ClassLoader
     *   invokestatic FabricCreativeTabBridge.complete(List, ClassLoader)List
     *   areturn
     * </pre>
     * 栈形状从 {@code [List] → areturn} 变成 {@code [List] → [List] → areturn}，
     * <b>净效果完全相同</b>，不增删跳转，frame 不用重算。
     */
    private static byte[] injectCreativeTabOrderBridge(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        var method = findMethod(node, "getSortedCreativeModeTabs");
        if (method == null) {
            return null;
        }
        org.objectweb.asm.tree.InsnNode target = null;
        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.ARETURN) {
                if (target != null) {
                    return null; // 多个 areturn 就别动，避免只补一半
                }
                target = (org.objectweb.asm.tree.InsnNode) insn;
            }
        }
        if (target == null) {
            return null;
        }
        var insns = method.instructions;
        insns.insertBefore(target, new org.objectweb.asm.tree.LdcInsnNode(
                org.objectweb.asm.Type.getObjectType("net/neoforged/neoforge/common/CreativeModeTabRegistry")));
        insns.insertBefore(target, new org.objectweb.asm.tree.MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getClassLoader",
                "()Ljava/lang/ClassLoader;",
                false));
        insns.insertBefore(target, new org.objectweb.asm.tree.MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "dev/mcloader/compat/dual/FabricCreativeTabBridge",
                "complete",
                "(Ljava/util/List;Ljava/lang/ClassLoader;)Ljava/util/List;",
                false));

        // 注意：这里必须 COMPUTE_MAXS。原方法体是 getstatic + areturn，maxStack=1；
        // 插进去的 ldc / invokevirtual 需要栈深 2，沿用旧 maxStack 会在类加载时报
        // "VerifyError: Operand stack overflow"。frame 仍由 ClassNode 原样带出，
        // 所以不需要 COMPUTE_FRAMES（也就不需要 getCommonSuperClass）。
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 客户端诊断：在 {@code CreativeTabsScreenPage.<init>} 的 {@code RETURN} 前
     * 插 {@code ALOAD 0; INVOKESTATIC CreativeTabPageDiag.onPage(Object)V}。
     *
     * <p>用来确认"玩家看到的每一页到底装了哪些标签页" —— 这是判断
     * Fabric mod 的创造标签页有没有真的进分页的唯一直接证据。
     * 空栈入空栈出、不增删跳转，frame 不用重算。
     */
    private static byte[] injectCreativeTabPageDiag(byte[] classfileBuffer) {
        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        var ctor = findMethod(node, "<init>");
        if (ctor == null) {
            return null;
        }
        org.objectweb.asm.tree.InsnNode target = null;
        for (var insn = ctor.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                if (target != null) {
                    return null; // 多个 return 就别动
                }
                target = (org.objectweb.asm.tree.InsnNode) insn;
            }
        }
        if (target == null) {
            return null;
        }
        var insns = ctor.instructions;
        insns.insertBefore(target, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        insns.insertBefore(target, new org.objectweb.asm.tree.MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "dev/mcloader/compat/dual/CreativeTabPageDiag",
                "onPage",
                "(Ljava/lang/Object;)V",
                false));

        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static org.objectweb.asm.tree.MethodNode findMethod(ClassNode node, String name) {
        for (var method : node.methods) {
            if (name.equals(method.name)) {
                return method;
            }
        }
        return null;
    }

    /** 需要落地字节码做离线核对的目标类（进世界前就会加载）。 */
    private static final java.util.Set<String> DUMP_TARGETS = java.util.Set.of(
            "net/minecraft/world/entity/Entity",
            "net/minecraft/world/entity/LivingEntity",
            "net/minecraft/world/entity/animal/fish/AbstractSchoolingFish",
            "net/minecraft/world/entity/animal/fish/Cod",
            "net/neoforged/neoforge/common/extensions/ILivingEntityExtension");

    /**
     * 把最终进入 {@code defineClass} 的字节码写到 {@code diag-classes/}，
     * 供事后 {@code javap} 核对接口表 / 方法表。只落固定的几个类，量很小。
     */
    private static void dumpClassBytes(String tag, byte[] bytes) {
        if (bytes == null) {
            return;
        }
        try {
            var dir = Path.of(System.getProperty("mcloader.dumpDir", "diag-classes"));
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.write(dir.resolve(tag + ".class"), bytes);
        } catch (Throwable ignored) {
            // 诊断用，失败不影响启动
        }
    }

    private static byte[] injectBlockBreakingBridge(byte[] classfileBuffer) {        var node = new ClassNode();
        new ClassReader(classfileBuffer).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"sameDestroyTarget".equals(method.name)) {
                continue;
            }
            org.objectweb.asm.tree.MethodInsnNode resetCall = null;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "shouldCauseBlockBreakReset".equals(call.name)
                        && "net/minecraft/world/item/ItemStack".equals(call.owner)) {
                    resetCall = call;
                    break;
                }
            }
            if (resetCall == null) {
                continue;
            }
            var hook = new org.objectweb.asm.tree.InsnList();
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                    "net/minecraft/client/multiplayer/MultiPlayerGameMode",
                    "destroyingItem", "Lnet/minecraft/world/item/ItemStack;"));
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
            hook.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                    "net/minecraft/client/multiplayer/MultiPlayerGameMode",
                    "minecraft", "Lnet/minecraft/client/Minecraft;"));
            hook.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                    "net/minecraft/client/Minecraft",
                    "player", "Lnet/minecraft/client/player/LocalPlayer;"));
            hook.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                    "dev/mcloader/compat/dual/FabricBlockBreakingBridge", "shouldReset",
                    "(ZLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Z", false));
            method.instructions.insert(resetCall, hook);
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static void premain(String arguments, Instrumentation instrumentation) {
        // 供 ensureModuleOpen 等 JVM 层操作使用（如 loot 桥跨 JPMS 模块反射）
        bridgeInstrumentation(instrumentation);
        // premain 跑在 java.lang.instrument 的回调里，此时 slf4j 的 provider 可能尚未绑定
        // （log4j2 由 FML 在更晚的阶段初始化）。这两行是唯一的例外：
        // 用 stdout 保证"agent 到底有没有挂上"这条事实一定可见，其余日志一律走 slf4j。
        LOGGER.info("[MCLoader/Compat] tool agent loaded");

        if (!Boolean.getBoolean("mcloader.dual")) {
            return;
        }

        // 关键：Mixin 默认的 initialiserInjectionMode=default 会用"最后一个同名字段赋值"
        // 或"最后一个 INVOKESPECIAL <init>" 作为字段初始化注入点。当目标构造器里有递归
        // new 自身（如 26.3 的 Pack 递归展开 children）时，注入点会落进循环体，
        // 导致部分实例的 mixin 字段保持 null。
        //
        // safe 模式把注入点固定在 super() 之后，对所有构造器都成立。
        // 必须在 premain 设置：MixinEnvironment 在 FMLLoader 阶段就读取该选项。
        if (System.getProperty("mixin.initialiserInjectionMode") == null) {
            System.setProperty("mixin.initialiserInjectionMode", "safe");
            LOGGER.info("[MCLoader/Compat] mixin.initialiserInjectionMode=safe (set by tool)");
        }

        // DFU 的 TaggedChoice 在 app loader 上，Mixin 够不到；Fabric 的扩展接口
        // 必须先定义在 app loader（TRANSFORMER 的 parent），否则 TRANSFORMER 里
        // Fabric 代码的 cast 拿到的是另一份 Class，类型同一性不成立。
        // 见 DfuTaggedChoiceBridge 类注释。
        var predefined = dev.mcloader.compat.dual.DfuTaggedChoiceBridge.predefineInterfaces(
                instrumentation,
                Path.of(System.getProperty("mcloader.fabricModsJar.dir",
                        System.getProperty("mcloader.fabricModsDir", "fabric-mods"))));
        for (String line : predefined) {
            LOGGER.info("[MCLoader/Compat] dfu bridge: " + line);
        }

        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader,
                    String className,
                    Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain,
                    byte[] classfileBuffer) {
                if (className != null && DUMP_TARGETS.contains(className)) {
                    dumpClassBytes(className.replace('/', '.') + ".in", classfileBuffer);
                }
                if ("net/minecraft/server/Main".equals(className)
                        || "net/minecraft/client/main/Main".equals(className)) {
                    // 双端共用同一个 dual bootstrap（幂等）：client 的 Main 不织的话
                    // FabricLoaderImpl 的 gameDir 不会设置，fabric-resource-loader 等
                    // 在 Options.load 时访问 getGameDir 会抛 "invoked too early?"
                    String side = className.endsWith("client/main/Main") ? "client" : "server";
                    var reader = new ClassReader(classfileBuffer);
                    var writer = new ClassWriter(0);
                    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                String signature, String[] exceptions) {
                            var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                            if ("main".equals(name) && "([Ljava/lang/String;)V".equals(descriptor)) {
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override
                                    public void visitCode() {
                                        super.visitCode();
                                        super.visitLdcInsn(side);
                                        super.visitMethodInsn(
                                                Opcodes.INVOKESTATIC,
                                                "dev/mcloader/compat/dual/DualLoaderBootstrap",
                                                "bootstrap",
                                                "(Ljava/lang/String;)V",
                                                false);
                                    }
                                };
                            }
                            return mv;
                        }
                    }, 0);
                    return writer.toByteArray();
                }
                if ("net/fabricmc/fabric/api/event/EventFactory".equals(className)) {
                    // 旧版 jarjar 里的 EventFactory 可能缺 create(Class)，
                    // 而主 Fabric API 的 ServerPlayerEvents 直接调它。
                    // 有就原样放行，没有就补一个语义等价的实现。
                    return injectEventFactoryCreateCompat(classfileBuffer);
                }
                if ("net/minecraft/client/Minecraft".equals(className)) {
                    return injectClientEntrypointsHook(classfileBuffer);
                }
                if ("net/neoforged/neoforge/client/ClientHooks".equals(className)) {
                    return injectPipBridgeHook(classfileBuffer);
                }
                if ("net/neoforged/neoforge/client/gui/GuiLayerManager".equals(className)) {
                    return injectHudBridgeHook(classfileBuffer);
                }
                if ("net/fabricmc/fabric/impl/client/rendering/hud/HudElementRegistryImpl".equals(className)) {
                    return rewriteHudRegistry(classfileBuffer);
                }
                if ("net/neoforged/fml/loading/FMLLoader".equals(className)) {
                    return injectGameContentHook(classfileBuffer);
                }
                if ("net/neoforged/neoforge/internal/CommonModLoader".equals(className)) {
                    return injectRegistryHook(classfileBuffer);
                }
                if ("net/minecraft/resources/RegistryDataLoader".equals(className)) {
                    return injectWorldRegistryHook(classfileBuffer);
                }
                if ("net/minecraft/server/packs/repository/PackRepository".equals(className)) {
                    return injectPackProbeHook(classfileBuffer);
                }
                if ("net/minecraft/resources/RegistryLoadTask$PendingRegistration".equals(className)) {
                    byte[] woven = injectConditionRewriteHook(classfileBuffer);
                    return injectLootBridge(woven == null ? classfileBuffer : woven);
                }
                if ("net/minecraft/resources/ResourceManagerRegistryLoadTask".equals(className)) {
                    return injectAllLoadedBridge(classfileBuffer);
                }
                if ("net/minecraft/resources/RegistryLoadTask".equals(className)) {
                    return injectMissingTagSkip(classfileBuffer);
                }
                if ("net/fabricmc/fabric/impl/biome/modification/BiomeModificationImpl".equals(className)) {
                    return injectSupplierWrapHook(classfileBuffer);
                }
                if ("net/neoforged/fml/loading/mixin/FMLClassBytecodeProvider".equals(className)) {
                    return injectMixinClassNodeHook(classfileBuffer);
                }
                // Fabric accessor 接口自身补 default mcloader$getConnection()，
                // 即使目标类没被补上接口/没有生成改名方法，也能转调原生 getConnection()。
                if ("net/fabricmc/fabric/mixin/networking/client/accessor/ClientCommonPacketListenerImplAccessor".equals(className)
                        || "net/fabricmc/fabric/mixin/networking/accessor/ServerCommonPacketListenerImplAccessor".equals(className)
                        || "net/fabricmc/fabric/mixin/recipe/sync/ServerCommonPacketListenerImplAccessor".equals(className)) {
                    return addNetworkingAccessorDefaultBridge(classfileBuffer);
                }
                // Fabric 的 payload 类型注册：记下 id，供 NeoForge checkPacket 放行。
                if ("net/fabricmc/fabric/impl/networking/PayloadTypeRegistryImpl".equals(className)) {
                    return recordFabricPayloadIds(classfileBuffer);
                }
                // c:version / c:register 交给 NeoForge 的同名实现，对齐 FFAPI。
                if ("net/fabricmc/fabric/impl/networking/CommonPacketsImpl".equals(className)) {
                    return emptyCommonPacketsInit(classfileBuffer);
                }
                // init() 置空后这两个 payload 类型不存在了，客户端不能再给它挂 receiver。
                if ("net/fabricmc/fabric/impl/networking/client/ClientNetworkingImpl".equals(className)) {
                    return dropCommonPacketReceivers(classfileBuffer);
                }
                // NeoForge 只放行自己协商过的 payload；Fabric 的通道永远不在里面。
                if ("net/neoforged/neoforge/network/registration/NetworkRegistry".equals(className)) {
                    return relaxNeoForgePayloadGate(classfileBuffer);
                }
                // Fabric 的 payload codec provider 必须按 codec 实例装（方向信息在实例上），
                // 否则同一个 id 在不同方向会拿到对方的 codec。
                if ("net/minecraft/network/protocol/common/ClientboundCustomPayloadPacket".equals(className)) {
                    return installFabricPayloadProviders(classfileBuffer, new String[] {
                        "CLIENTBOUND_PLAY", "CLIENTBOUND_CONFIGURATION"});
                }
                if ("net/minecraft/network/protocol/common/ServerboundCustomPayloadPacket".equals(className)) {
                    return installFabricPayloadProviders(classfileBuffer, new String[] {"SERVERBOUND"});
                }
                // 进世界后打一份注册表统计，用来验证 Fabric mod 的内容是否真的注册上了。
                if ("net/minecraft/server/MinecraftServer".equals(className)) {
                    return injectRegistryDump(classfileBuffer);
                }
                // 对齐 FFAPI：minecraft:register/unregister 必须发 NeoForge payload 类型，
                // 入站也必须能识别 NeoForge 类型。
                if ("net/fabricmc/fabric/impl/networking/AbstractChanneledNetworkAddon".equals(className)) {
                    byte[] out = classfileBuffer;
                    byte[] a = rewriteFabricRegistrationPayloads(out);
                    if (a != null) {
                        out = a;
                    }
                    byte[] b = rewriteRegistrationPayloadCallers(out);
                    if (b != null) {
                        out = b;
                    }
                    byte[] c = addRegistrationHandleBridge(out);
                    if (c != null) {
                        out = c;
                    }
                    return out == classfileBuffer ? null : out;
                }
                if ("net/fabricmc/fabric/impl/networking/client/ClientCommonNetworkAddon".equals(className)
                        || "net/fabricmc/fabric/impl/networking/server/ServerConfigurationNetworkAddon".equals(className)
                        || "net/fabricmc/fabric/impl/networking/server/ServerPlayNetworkAddon".equals(className)) {
                    // 注意：这两个改写必须串联。之前 ServerConfigurationNetworkAddon 在
                    // rewriteRegistrationPayloadCallers 命中后就直接 return，导致
                    // rewriteNetworkingAccessorCallers 从未执行，getConnection 调用点残留。
                    byte[] out = classfileBuffer;
                    byte[] a = rewriteRegistrationPayloadCallers(out);
                    if (a != null) {
                        out = a;
                    }
                    byte[] b = rewriteNetworkingAccessorCallers(out);
                    if (b != null) {
                        out = b;
                    }
                    return out == classfileBuffer ? null : out;
                }
                // @Accessor 在 MixinClassNodeBridge 里改名为 mcloader$getConnection，
                // 这里同步改写所有 Fabric 调用点（networking client/server、recipe sync）。
                if ("net/fabricmc/fabric/impl/networking/client/ClientConfigurationNetworkAddon".equals(className)
                        || "net/fabricmc/fabric/impl/networking/server/ServerConfigurationNetworkAddon".equals(className)
                        || "net/fabricmc/fabric/impl/recipe/sync/RecipeSyncImpl".equals(className)) {
                    return rewriteNetworkingAccessorCallers(classfileBuffer);
                }
                // NeoForge 已有 public getConnection()：把 Fabric accessor 接口补到目标类上，
                // 让原 Fabric impl 的 cast 继续可用（@Accessor 本身在 MixinClassNodeBridge 里改名）。
                if ("net/minecraft/client/multiplayer/ClientCommonPacketListenerImpl".equals(className)
                        || "net/minecraft/server/network/ServerCommonPacketListenerImpl".equals(className)) {
                    return addFabricNetworkingAccessorInterface(classfileBuffer);
                }
                // DFU 在 app classpath 上，Mixin 够不到；Fabric 的 TaggedChoiceExtension
                // 接口必须在 app loader 侧织入，否则运行期 cast 必然 CCE。
                // 见 DfuTaggedChoiceBridge 的类注释。
                if ("net/minecraft/world/item/Item".equals(className)) {
                    return injectItemUseBridge(classfileBuffer);
                }
                if ("net/minecraft/world/item/ItemStack".equals(className)) {
                    byte[] woven = injectDamageBridge(classfileBuffer);
                    if (woven != null) {
                        return woven;
                    }
                    return injectEnchantmentBridge(classfileBuffer);
                }
                if ("net/minecraft/server/level/ServerPlayerGameMode".equals(className)) {
                    return injectBlockBreakBridge(classfileBuffer);
                }
                // NeoForge 把 getCloneItemStack 改成 (BlockPos, LevelReader, Z, Player)，
                // Fabric 的 @WrapOperation 扫不到目标会抛 critical 注入错误。删掉那个
                // handler，改在 patched 类上等价注入。
                if ("net/fabricmc/fabric/mixin/event/interaction/ServerGamePacketListenerImplMixin"
                        .equals(className)) {
                    return dropFabricPickItemBlockHandler(classfileBuffer);
                }
                if ("net/minecraft/server/network/ServerGamePacketListenerImpl".equals(className)) {
                    return injectPickItemBridge(classfileBuffer);
                }
                // NeoForge 把 isSameItemSameComponents 换成 !shouldCauseBlockBreakReset（极性相反），
                // Fabric 的 @Redirect 扫不到目标。见 FabricBlockBreakingBridge。
                if ("net/minecraft/client/multiplayer/MultiPlayerGameMode".equals(className)) {
                    return injectBlockBreakingBridge(classfileBuffer);
                }
                if ("net/minecraft/client/renderer/block/FluidRenderer".equals(className)) {
                    return injectFluidOverlayBridge(classfileBuffer);
                }
                // NeoForge 只认 EMPTY/WATER/LAVA/MILK 的 getFluidType，其余一律 throw；
                // Fabric 流体没有 FluidType 概念 → TechReborn 的 76 个流体一碰邻居更新就崩。
                // 对齐 FFAPI ffapi-fluid-types：在 new RuntimeException 处改成返回桥接实例。
                if ("net/neoforged/neoforge/client/gui/CreativeTabsScreenPage".equals(className)) {
                    return injectCreativeTabPageDiag(classfileBuffer);
                }
                if ("net/neoforged/neoforge/common/CreativeModeTabRegistry".equals(className)) {
                    return injectCreativeTabOrderBridge(classfileBuffer);
                }
                if ("net/neoforged/neoforge/common/CommonHooks".equals(className)) {
                    return injectFluidTypeBridge(classfileBuffer);
                }
                if ("net/minecraft/world/entity/LivingEntity".equals(className)) {
                    byte[] woven = fixLivingEntitySelfShadow(classfileBuffer);
                    if (woven != null) {
                        dumpClassBytes("net.minecraft.world.entity.LivingEntity.out", woven);
                        return woven;
                    }
                }
                if ("net/minecraft/world/entity/projectile/FishingHook".equals(className)) {
                    return injectFishingBridge(classfileBuffer);
                }
                if ("net/minecraft/world/entity/vehicle/boat/AbstractBoat".equals(className)) {
                    return injectBoatBridge(classfileBuffer);
                }
                if (className != null && className.startsWith("com/mojang/datafixers/types/templates/TaggedChoice")) {
                    byte[] woven = dev.mcloader.compat.dual.DfuTaggedChoiceBridge.transform(className, classfileBuffer);
                    if (woven != null) {
                        return woven;
                    }
                }
                if (!INJECTION_REMAP.isEmpty() && className != null) {
                    byte[] rewritten = tryRemapInjection(className, classfileBuffer);
                    if (rewritten != null) {
                        return rewritten;
                    }
                }
                return null;
            }
        });
        // 同 premain 首行：这里仍在 JVM 启动早期，日志后端未就绪，保留 stdout。
        LOGGER.info("[MCLoader/Compat] dual-loader transformer installed");
    }

    public static void agentmain(String arguments, Instrumentation instrumentation) {
        premain(arguments, instrumentation);
    }

    private static byte[] injectDualBootstrap(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("main".equals(name) && "([Ljava/lang/String;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/DualLoaderBootstrap",
                                    "bootstrap",
                                    "()V",
                                    false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 在 {@code FMLLoader.buildTransformingLoader(..., gameContent)} 调用前把 Fabric mod jar
     * 加进 gameContent。这里只包住那个调用点，不碰 FML 源码。
     */
    private static byte[] injectGameContentHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"create".equals(name)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && "net/neoforged/fml/loading/FMLLoader".equals(owner)
                                && "buildTransformingLoader".equals(methodName)) {
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricGameLayerInjector",
                                    "inject",
                                    "(Ljava/util/List;)Ljava/util/List;",
                                    false);
                        }
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * Fabric 26.3 用 {@code WorldLoaderMixin} 把 {@code DynamicRegistries.getWorldRegistries()}
     * 替换进 {@code RegistryDataLoader.load} 的 registry-data 列表。NeoForge 给这个 load 增加了
     * 参数并重排了注入点，Fabric 的 mixin 在 NeoForge 游戏层完全失效，导致
     * {@code fabric:biome_modifier} 从未进入 RegistryAccess（"Missing registry"）。
     *
     * <p>这里在所有公开重载最终汇聚的私有 {@code load(LoaderFactory, List, List, Executor, boolean)}
     * 入口处包住 registry-data 列表参数（slot 2），由反射桥接补进 Fabric 动态 registry。
     * 只匹配带 LoaderFactory 且末参为 boolean 的那个描述符，避免误伤其它重载。
     */
    private static byte[] injectWorldRegistryHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"load".equals(name)
                        || !descriptor.contains("RegistryDataLoader$LoaderFactory")
                        || !descriptor.endsWith("Z)Ljava/util/concurrent/CompletableFuture;")) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 2);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/mcloader/compat/dual/FabricDynamicRegistryBridge",
                                "mergeWorldRegistries",
                                "(Ljava/util/List;)Ljava/util/List;",
                                false);
                        super.visitVarInsn(Opcodes.ASTORE, 2);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 在 NeoForge 的 registry 冻结窗口里调用 Fabric 入口点。
     *
     * <p>真实 mod 的 {@code onInitialize} 会直接 {@code Registry.register(...)}
     * （RebornCore 注册 sound_event、Reborn Energy 注册 data_component_type）。
     * Fabric 的语义保证这些调用发生在 registry 冻结之前，NeoForge 里对应的窗口只有一个：
     *
     * <pre>
     * CommonModLoader.begin() 的 "Registry initialization" 任务体：
     *   RegistryManager.postNewRegistryEvent()
     *   GameData.unfreezeData()        &lt;- 解冻
     *   GameData.postRegisterEvents()  &lt;- NeoForge mod 的 RegisterEvent，必须与它并列
     *   GameData.freezeData()          &lt;- 冻结
     * </pre>
     *
     * <p>所以注入点选在 {@code postRegisterEvents()} 调用之前：此时 registry 已解冻、
     * 内置 registry 早已 {@code Bootstrap.bootStrap()}，Fabric 入口点可以与 NeoForge
     * 的注册事件并行写入，最后统一冻结。
     */
    /**
     * 把 Fabric 的 {@code fabric:load_conditions} 就地改写成 NeoForge 的 {@code neoforge:conditions}。
     *
     * <p>NeoForge 26.3 已经用 {@code ConditionalOps.createConditionalCodec(...)} 原生实现了
     * 条件加载，所以 fabric-resource-conditions 的 mixin 找不到注入点（Scanned 0 target(s)）。
     * 但真实 mod（TechReborn）的 recipe 仍然写着 {@code fabric:load_conditions}，
     * 不转换就会在缺 AE2 时抛 "Unknown registry key: ae2:certus_quartz_dust"。
     *
     * <p>注入位置：{@code loadFromResource} 里
     * <pre>
     *   invokestatic StrictJsonParser.parse(Reader) : JsonElement
     *   astore 5
     * </pre>
     * 在 {@code astore 5} 之后把该 JsonElement 过一遍重写器，结果写回 slot 5。
     * 这里只依赖"解析结果存在局部变量里"这个结构，不依赖方法签名，因此 NeoForge 换参数也不受影响。
     */
    private static byte[] injectConditionRewriteHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"loadFromResource".equals(name)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean sawParse;
                    private boolean hooked;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        if (opcode == Opcodes.INVOKESTATIC
                                && "net/minecraft/util/StrictJsonParser".equals(owner)
                                && "parse".equals(methodName)) {
                            sawParse = true;
                        }
                    }

                    @Override
                    public void visitVarInsn(int opcode, int varIndex) {
                        super.visitVarInsn(opcode, varIndex);
                        if (!hooked && sawParse && opcode == Opcodes.ASTORE) {
                            hooked = true;
                            // slot[varIndex] = FabricConditionRewriter.rewriteElement(slot[varIndex])
                            super.visitVarInsn(Opcodes.ALOAD, varIndex);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricConditionRewriter",
                                    "rewriteElement",
                                    "(Lcom/google/gson/JsonElement;)Lcom/google/gson/JsonElement;",
                                    false);
                            super.visitVarInsn(Opcodes.ASTORE, varIndex);
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * Fabric loot hook（Rule 38 loot 半边）：在
     * {@code RegistryLoadTask$PendingRegistration.loadFromResource} 的每个 ARETURN 前插入
     * {@code FabricLootBridge.modifyLootTable(either, key, ops)}，把解析完成的 LootTable
     * 送进 LootTableEvents.REPLACE / MODIFY（registry 冻结前，语义与 FFAPI 一致）。
     *
     * <p>签名（static）：slot 0=Decoder, 1=RegistryOps, 2=ResourceKey, 3=Resource。
     * 用 maxLocals 作为追加槽位，COMPUTE_MAXS 重算栈深；ARETURN 前无新分支，
     * 原 StackMapTable 帧不受影响，因此不需要 COMPUTE_FRAMES（后者会因 MC 类不在
     * agent classpath 而解析失败）。
     */
    private static byte[] injectLootBridge(byte[] input) {
        var node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        boolean woven = false;
        int sites = 0;
        for (org.objectweb.asm.tree.MethodNode mn : node.methods) {
            if (!"loadFromResource".equals(mn.name)) {
                continue;
            }
            int tmp = mn.maxLocals;
            for (var it = mn.instructions.iterator(); it.hasNext();) {
                var ins = it.next();
                if (ins.getOpcode() != Opcodes.ARETURN) {
                    continue;
                }
                sites++;
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, tmp));
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, tmp));
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        "dev/mcloader/compat/dual/FabricLootBridge",
                        "modifyLootTable",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                        false));
                // Bridge 返回 Object；loadFromResource 的签名是 Either——
                // verifier 要求栈顶与签名一致，补一次 CHECKCAST
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.TypeInsnNode(
                        Opcodes.CHECKCAST, "com/mojang/datafixers/util/Either"));
                woven = true;
            }
        }
        if (!woven) {
            return null;
        }
        LOGGER.info("[MCLoader/Compat] loot bridge: wove FabricLootBridge into "
                + "PendingRegistration.loadFromResource (" + sites + " ARETURN site(s))");
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * LootTableEvents.ALL_LOADED（Rule 38 后半边）：在
     * {@code ResourceManagerRegistryLoadTask.lambda$load$3}（元素已注册、tags 已
     * 加载的收尾 consumer）的每个 ARETURN 前插入
     * {@code FabricLootBridge.allLoaded(task)}。仅此 task 是 LOOT_TABLE 时
     * Bridge 内部才会真正触发事件。
     */
    private static byte[] injectAllLoadedBridge(byte[] input) {
        var node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        boolean woven = false;
        for (org.objectweb.asm.tree.MethodNode mn : node.methods) {
            if (!"lambda$load$3".equals(mn.name)) {
                continue;
            }
            for (var it = mn.instructions.iterator(); it.hasNext(); ) {
                var ins = it.next();
                // lambda$load$3 是 void 收尾 consumer，末尾是 RETURN 而非 ARETURN
                if (ins.getOpcode() != Opcodes.RETURN) {
                    continue;
                }
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                mn.instructions.insertBefore(ins, new org.objectweb.asm.tree.MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        "dev/mcloader/compat/dual/FabricLootBridge",
                        "allLoaded",
                        "(Ljava/lang/Object;)V",
                        false));
                woven = true;
            }
        }
        if (!woven) {
            return null;
        }
        LOGGER.info("[MCLoader/Compat] loot bridge: wove FabricLootBridge.allLoaded into "
                + "ResourceManagerRegistryLoadTask.lambda$load$3");
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 诊断用：在 {@code PackRepository.rebuildSelected} 入口枚举当前所有 Pack 实例，
     * 检查 Mixin 注入的 {@code parentsPredicate} 是否为空。仅在
     * {@code -Dmcloader.probePack=true} 时真正打印，平时零开销。
     */
    private static byte[] injectPackProbeHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"rebuildSelected".equals(name)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL,
                                "net/minecraft/server/packs/repository/PackRepository",
                                "getAvailablePacks",
                                "()Ljava/util/Collection;",
                                false);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/mcloader/compat/dual/PackFieldProbe",
                                "inspect",
                                "(Ljava/lang/Iterable;)V",
                                false);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 在 {@code GameData.postRegisterEvents()} 之前调用 Fabric 入口点。
     */
    private static byte[] injectRegistryHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                // 目标方法在匿名/私有 lambda 里，方法名不稳定；靠里面的调用序列识别，
                // 所以这里对所有方法都挂 visitor，由 visitMethodInsn 决定是否注入。
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean hooked;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        if (!hooked
                                && opcode == Opcodes.INVOKESTATIC
                                && "net/neoforged/neoforge/registries/GameData".equals(owner)
                                && "postRegisterEvents".equals(methodName)) {
                            hooked = true;
                            // 先调 Fabric 入口点，再让 NeoForge 派发自己的 RegisterEvent。
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/DualLoaderBootstrap",
                                    "invokeEntrypoints",
                                    "()V",
                                    false);
                        }
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * fabric-biome-api 的 {@code BiomeModificationImpl} 用 AW 权限直接写
     * {@code ChunkGenerator.featuresPerStep}，写的是 Guava memoize supplier；
     * NeoForge 补丁过的 {@code refreshFeaturesPerStep()} 读它时 {@code checkcast Lazy}。
     * 这里在该类的每个 {@code putfield featuresPerStep} 之前插入包装调用，写入值变成
     * NeoForge 认识的 {@code Lazy}（它实现 Supplier，对 Fabric 侧透明）。
     */
    private static byte[] injectSupplierWrapHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        if (opcode == Opcodes.PUTFIELD
                                && "net/minecraft/world/level/chunk/ChunkGenerator".equals(owner)
                                && "featuresPerStep".equals(name)) {
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricDynamicRegistryBridge",
                                    "wrapSupplierForNeoForge",
                                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                                    false);
                            super.visitTypeInsn(Opcodes.CHECKCAST, "java/util/function/Supplier");
                        }
                        super.visitFieldInsn(opcode, owner, name, descriptor);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 缺失 convention tag 的条目按「跳过」处理
     * （{@code RegistryLoadTask.lambda$registerElements$2}）。
     *
     * <p>这个方法决定一条注册结果如何处理：
     * <pre>
     *   if (error == SKIPPED_CONDITIONAL_ELEMENT_MARKER) log.debug("conditions not met");
     *   else if (error != SKIPPED_ELEMENT_MARKER) loadingErrors.put(key, error);   // ← 致命
     * </pre>
     * 也就是说，唯一决定"这条失败是否让整份数据包加载中止"的地方就是这里。
     *
     * <p>混合部署下有一种单人加载器不会出现的组合：TechReborn 的 recipe 带
     * {@code fabric:load_conditions: all_mods_loaded: [ae2]}，AE2 在场时条件成立、
     * recipe 进入解析，但它引用的是<b>旧版 convention tag 布局</b>
     * （{@code c:certus_quartz} / {@code c:ores/certus_quartz}），而当前 AE2 提供的是
     * {@code c:gems/certus_quartz} / {@code c:dusts/certus_quartz}。两边都在正常工作，
     * 只是约定命名对不上——这是两个 mod 的版本不匹配，与加载器无关。
     *
     * <p>工具不替 mod 编数据，也不该让服务器起不来。这里把「由缺失 {@code c:} tag 引起的
     * 失败」改写成 {@code SKIPPED_ELEMENT_MARKER}，与"条件未满足"同等对待：
     * 该条不加载，其余数据照常。其它异常原样保留，真实数据错误仍会暴露。
     *
     * <p>实现方式：方法开头把参数 2（Exception）通过桥接方法过滤一次——
     * 命中则替换为 marker，后续原有逻辑无须改动。
     */
    private static byte[] injectMissingTagSkip(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                // (PendingRegistration, Exception)V
                if (!"lambda$registerElements$2".equals(name)
                        || !"(Lnet/minecraft/resources/RegistryLoadTask$PendingRegistration;Ljava/lang/Exception;)V".equals(descriptor)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        // arg2 = FabricDynamicRegistryBridge.downgradeMissingTag(arg2, arg1)
                        super.visitVarInsn(Opcodes.ALOAD, 2);
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/mcloader/compat/dual/FabricDynamicRegistryBridge",
                                "downgradeMissingTag",
                                "(Ljava/lang/Exception;Ljava/lang/Object;)Ljava/lang/Exception;",
                                false);
                        super.visitVarInsn(Opcodes.ASTORE, 2);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 在 {@code FMLClassBytecodeProvider.getClassNode(...)} 返回前改写 mixin 的注解。
     *
     * <p>Mixin 读 mixin 类不走类加载，只走这条路径，因此这里是唯一能改到的地方。
     * 改写只动 {@code @At} 的 value/target，方法体一律不碰。
     */
    /**
     * 把 Fabric 的 {@code EnchantmentEvents.ALLOW_ENCHANTING} 接进 NeoForge 的
     * {@code ItemStack.supportsEnchantment(Holder)}。
     *
     * <p>Fabric 侧三个 {@code callAllowEnchantingEvent} handler 因签名不兼容无法保留
     * （见 InjectionRemapTable 里的 DROP 记录），但事件本身可以救回来：
     * 在 {@code supportsEnchantment} 的每个 {@code IRETURN} 前插入
     * {@code FabricEnchantmentBridge.allow(this, holder, original)}。
     */
    private static byte[] injectEnchantmentBridge(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"supportsEnchantment".equals(name)
                        || !"(Lnet/minecraft/core/Holder;)Z".equals(descriptor)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) {
                            // 栈上：[boolean]
                            super.visitVarInsn(Opcodes.ALOAD, 0);  // this (ItemStack)
                            super.visitVarInsn(Opcodes.ALOAD, 1);  // holder
                            // 重排成 (stack, holder, original)
                            super.visitInsn(Opcodes.SWAP);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricEnchantmentBridge",
                                    "allow",
                                    "(Ljava/lang/Object;Ljava/lang/Object;Z)Z",
                                    false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 把 Fabric 的 {@code ItemEvents.UseOnCallback} 接进 NeoForge 的
     * {@code Item#useOn(ItemStack, UseOnContext)}。
     *
     * <p>Fabric 的 {@code ItemStackMixin#handleUseOnEvent} 因签名不兼容无法保留
     *（见 InjectionRemapTable 里的 DROP 记录），但事件本身可以救回来：
     * 在 {@code Item.useOn} 的每个 {@code ARETURN} 前插入
     * {@code FabricItemUseBridge.onUseOn(item, stack, context, original)}。
     */
    private static byte[] injectItemUseBridge(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"useOn".equals(name)
                        || !descriptor.contains("ItemStack")
                        || !descriptor.endsWith("Lnet/minecraft/world/InteractionResult;")) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ARETURN) {
                            // 栈顶：[InteractionResult]
                            // 槽位：0=this(Item), 1=ItemStack, 2=UseOnContext
                            super.visitInsn(Opcodes.DUP);                            // [..., result, result]
                            super.visitVarInsn(Opcodes.ASTORE, 3);                   // [..., result], slot3 = result
                            super.visitVarInsn(Opcodes.ALOAD, 0);                    // [..., result, item]
                            super.visitVarInsn(Opcodes.ALOAD, 1);                    // [..., result, item, stack]
                            super.visitVarInsn(Opcodes.ALOAD, 2);                    // [..., result, item, stack, context]
                            super.visitVarInsn(Opcodes.ALOAD, 3);                    // [..., result, item, stack, context, result]
                            // 栈顶到栈底：result(4th), context(3rd), stack(2nd), item(1st) ← INVOKESTATIC 逆序弹出，正好匹配
                            // (Item, ItemStack, UseOnContext, InteractionResult) -> InteractionResult
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricItemUseBridge",
                                    "onUseOn",
                                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                                    false);
                            // 栈：[..., result(old), newResult] → 弹掉旧结果
                            super.visitInsn(Opcodes.POP);                            // [..., newResult]
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 把 Fabric 的 {@code CustomDamageHandler} 接进 NeoForge 的
     * {@code ItemStack#hurtAndBreak(int, ServerLevel, LivingEntity, Consumer)}。
     *
     * <p>Fabric 的 {@code ItemStackMixin#handleUseOnEvent} 因签名不兼容无法保留
     *（见 InjectionRemapTable 里的 DROP 记录），但事件本身可以救回来：
     * 在 {@code Item.damageItem} 调用之后、{@code processDurabilityChange} 调用之前，
     * 插入 {@code FabricDamageBridge.adjustDamage(stack, amount, entity, originalDamage)}。
     * Fabric handler 若返回不同值则以 Fabric 为准，否则保留 NeoForge 原生结果。
     */
    private static byte[] injectDamageBridge(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"hurtAndBreak".equals(name)
                        || !descriptor.equals(
                                "(ILnet/minecraft/server/level/ServerLevel;"
                                + "Lnet/minecraft/world/entity/LivingEntity;"
                                + "Ljava/util/function/Consumer;)V")) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean sawDamageItem;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && "net/minecraft/world/item/Item".equals(owner)
                                && "damageItem".equals(methodName)
                                && methodDescriptor.contains("ItemStack")
                                && methodDescriptor.endsWith(";I)")) {
                            sawDamageItem = true;
                        }
                    }

                    @Override
                    public void visitVarInsn(int opcode, int varIndex) {
                        if (sawDamageItem && opcode == Opcodes.ISTORE && varIndex == 1) {
                            sawDamageItem = false;
                            // 栈顶: [int damage] —— Item.damageItem 的返回值
                            // slot: 0=this(ItemStack), 1=amount(未被 istore_1 覆盖),
                            //       2=ServerLevel, 3=LivingEntity, 4=Consumer
                            super.visitInsn(Opcodes.DUP);                            // [damage, damage]
                            super.visitVarInsn(Opcodes.ALOAD, 0);                    // [damage, damage, stack]
                            super.visitVarInsn(Opcodes.ILOAD, 1);                    // [damage, damage, stack, amount]
                            super.visitVarInsn(Opcodes.ALOAD, 3);                    // [damage, damage, stack, amount, entity]
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricDamageBridge",
                                    "adjustDamage",
                                    "(Lnet/minecraft/world/item/ItemStack;I"
                                    + "Lnet/minecraft/world/entity/LivingEntity;I)I",
                                    false);                                          // [damage, adjustedDamage]
                            super.visitInsn(Opcodes.SWAP);                          // [adjustedDamage, damage]
                            super.visitInsn(Opcodes.POP);                           // [adjustedDamage]
                        }
                        super.visitVarInsn(opcode, varIndex);                       // istore_1 存储 adjustedDamage
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 把 Fabric 的 {@code PlayerBlockBreakEvents} 接进 NeoForge 的
     * {@code ServerPlayerGameMode#destroyBlock(BlockPos)}。
     *
     * <p>Fabric 的 {@code ServerPlayerGameModeMixin#onBlockBroken} 因 NeoForge 把
     * {@code Block.destroy} 调用抽进 {@code removeBlock(pos,state,drop,tool)} 私有方法、
     * 并增加了 {@code dropBlock}/{@code tool} 参数，handler 签名无法适配，只能 DROP。
 * 但事件本身可以救回来：
 * <ul>
 *   <li>Before：把 {@code beforeBlockBreak(...)} 的返回值<em>并进</em> NeoForge 自己那道
 *       {@code blockActionRestricted(...)Z} 守卫的 {@code IFEQ}，取消时走原有的
 *       {@code ICONST_0 / IRETURN} 出口；</li>
 *   <li>After：在两个 {@code ICONST_1 + IRETURN} 成功出口之前插入
 *       {@code afterBlockBreak(...)}。</li>
 * </ul>
 * 两套判定与 NeoForge 原生的 {@code BreakBlockEvent} 并行，不是二选一。
 *
 * <p><b>为什么不用"插入 {@code if (!ok) return false;} 分支"</b>：这条路径踩过两次坑。
 * <ol>
 *   <li>逻辑错：{@code IFEQ label} 后面紧跟 {@code label}，两个方向都落到取消块，
 *       等于无条件返回 {@code false}，方块永远敲不掉；</li>
 *   <li>校验错：新插入的跳转目标处没有栈映射帧，JVM 报
 *       {@code VerifyError: Expecting a stackmap frame at branch target 64}
 *       —— 而且这个位置 {@code blockEntity} 刚进 locals[4]，手写 {@code F_SAME} 会把
 *       locals[4] 描述成 top，后续 {@code aload 4} 照样炸。</li>
 * </ol>
 * 改成"把返回值 IOR 进已有判断"后，栈形状是 {@code int -> int}，既没有新跳转目标，
 * 也没有新局部变量，帧完全不用动（同一个思路见 {@link #relaxNeoForgePayloadGate}）。
 */
    private static byte[] injectBlockBreakBridge(byte[] input) {
        var node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        boolean changed = false;
        for (var method : node.methods) {
            if (!"destroyBlock".equals(method.name)
                    || !"(Lnet/minecraft/core/BlockPos;)Z".equals(method.desc)) {
                continue;
            }
            var insns = method.instructions;

            // ---------- Before ----------
            // NeoForge 的 destroyBlock 里有一道现成的守卫：
            //   INVOKEVIRTUAL ServerPlayer.blockActionRestricted(Level, BlockPos, GameType)Z
            //   IFEQ 104            // 未受限 -> 继续；受限 -> 落到 ICONST_0 / IRETURN
            //   ICONST_0
            //   IRETURN
            // 把 Fabric 的 Before 结果并进这次判断：
            //   ...blockActionRestricted()Z
            //   <level, player, pos, state, blockEntity> beforeBlockBreak()Z
            //   ICONST_1; IXOR        // before ^ 1，0 表示"允许"
            //   IOR                   // 受限 || 被取消
            //   IFEQ 104              // 复用原分支，不新增跳转目标
            org.objectweb.asm.tree.MethodInsnNode restricted = null;
            for (var insn = insns.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "blockActionRestricted".equals(call.name)
                        && "net/minecraft/server/level/ServerPlayer".equals(call.owner)) {
                    restricted = call;
                    break;
                }
            }
            if (restricted != null) {
                var after = restricted.getNext();
                if (after != null && after.getOpcode() == Opcodes.IFEQ) {
                    var hook = new org.objectweb.asm.tree.InsnList();
                    hook.add(loadBreakArgs());
                    hook.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                            "dev/mcloader/compat/dual/FabricBlockBreakBridge", "beforeBlockBreak",
                            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                                    + "Ljava/lang/Object;Ljava/lang/Object;)Z",
                            false));
                    hook.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                    hook.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IXOR));
                    hook.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IOR));
                    insns.insertBefore(after, hook);
                    changed = true;
                }
            }

            // ---------- After ----------
            // Fabric 原版挂在 Block.destroy(...) 之前；NeoForge 把这次调用抽进了
            // removeBlock(pos, state, drop, tool)，字节码里已不存在 Block.destroy，
            // 于是改挂在两个 "成功返回 true" 的出口上：ICONST_1 + IRETURN。
            for (var insn = insns.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() != Opcodes.ICONST_1) {
                    continue;
                }
                var next = insn.getNext();
                if (next == null || next.getOpcode() != Opcodes.IRETURN) {
                    continue;
                }
                var hook = new org.objectweb.asm.tree.InsnList();
                hook.add(loadBreakArgs());
                hook.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                        "dev/mcloader/compat/dual/FabricBlockBreakBridge", "afterBlockBreak",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                                + "Ljava/lang/Object;Ljava/lang/Object;)V",
                        false));
                insns.insertBefore(insn, hook);
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * 压入 {@code destroyBlock} 的 5 个事件参数：level、player、pos、state、blockEntity。
     *
     * <p>全部用局部变量槽位读取，不依赖具体方法名，所以 Before / After 两处共用：
     * <pre>
     *   ALOAD 0; GETFIELD level        // ServerLevel
     *   ALOAD 0; GETFIELD player       // ServerPlayer
     *   ALOAD 1                        // BlockPos
     *   ALOAD 2                        // BlockState
     *   ALOAD 4                        // BlockEntity
     * </pre>
     */
    private static org.objectweb.asm.tree.InsnList loadBreakArgs() {
        var il = new org.objectweb.asm.tree.InsnList();
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                "net/minecraft/server/level/ServerPlayerGameMode",
                "level", "Lnet/minecraft/server/level/ServerLevel;"));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                "net/minecraft/server/level/ServerPlayerGameMode",
                "player", "Lnet/minecraft/server/level/ServerPlayer;"));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 4));
        return il;
    }

    /**
     * 把 Fabric 的钓竿检查语义接进 NeoForge 的
     * {@code FishingHook#shouldStopFishing(Player)}。
     *
     * <p>NeoForge 把原来的 {@code ItemStack.is(FishingRodItem.class)} 换成了
     * {@code ItemStack.canPerformAction(ItemAbilities.FISHING_ROD_CAST)}，
     * 分别检查主手与副手。Fabric 的 {@code FishingHookMixin#allowModdedRods}
     * 原为 {@code @WrapOperation} 拦截 {@code ItemStack.is(Object)}，检查
     * {@code instanceof FishingRodItem}，签名无法适配，只能 DROP。
     *
     * <p>在每个 {@code canPerformAction} 调用之后、结果 {@code istore} 之前，
     * 插入 {@code FabricFishingBridge.modifyCanCast(original, itemStack)}。
     * 若 Fabric 返回 {@code false}，则当作 {@code canPerformAction} 返回
     * {@code false}（即不允许用该物品钓鱼）。
     *
     * 与 NeoForge 原生的 {@code ItemAbility} 机制并行，不是二选一。
     */
    private static byte[] injectFishingBridge(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"shouldStopFishing".equals(name)
                        || !"(Lnet/minecraft/world/entity/player/Player;)Z".equals(descriptor)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private int canPerformCount;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && "net/minecraft/world/item/ItemStack".equals(owner)
                                && "canPerformAction".equals(methodName)) {
                            // 栈顶: [boolean original] —— canPerformAction 的返回值
                            // DUP -> [original, original]
                            super.visitInsn(Opcodes.DUP);
                            // ALOAD itemStack: 需要知道是哪一手。
                            // 在 shouldStopFishing 中，第一个 canPerformAction 检查主手（slot 2），
                            // 第二个检查副手（slot 3）。用一个计数器区分。
                            super.visitVarInsn(Opcodes.ALOAD, canPerformCount == 0 ? 2 : 3);
                            canPerformCount++;
                            // INVOKESTATIC modifyCanCast(boolean, Object) -> boolean
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricFishingBridge",
                                    "modifyCanCast",
                                    "(ZLjava/lang/Object;)Z",
                                    false);                                          // [modified]
                            // 栈: [modified] —— 后续的 istore 正常存储
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * 把 Fabric 的流体-船交互语义接进 NeoForge 的
     * {@code AbstractBoat#canBoatInFluid(FluidState)}。
     *
     * <p>Fabric 的 {@code AbstractBoatMixin#customFluidSupport} 原为 {@code @WrapOperation}，
     * 拦截 {@code FluidState.is(TagKey)}，检查是否为水或自定义流体的
     * {@code FluidBehavior#canSupportBoat()}。NeoForge 把所有
     * {@code fluidState.is(FluidTags.WATER)} 换成了
     * {@code this.canBoatInFluid(fluidState)}，Fabric handler 签名无法适配，只能 DROP。
     *
     * <p>在两处 {@code invokevirtual canBoatInFluid} 调用之后插入
     * {@code FabricBoatBridge.modifyCanBoat(original, boat)}。若 NeoForge 已返回
     * {@code true} 直接保留；若返回 {@code false}，则通过 {@code AbstractBoat}
     * 重新查询当前位置流体状态，检查 Fabric 的
     * {@code EntityFluidInteractionRegistry} 中的 {@code FluidBehavior#canSupportBoat()}。
     *
     * 与 NeoForge 原生的 {@code IAbstractBoatExtension} 机制并行，不是二选一。
     */
    private static byte[] injectBoatBridge(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && "net/minecraft/world/entity/vehicle/boat/AbstractBoat".equals(owner)
                                && "canBoatInFluid".equals(methodName)) {
                            // 栈顶: [boolean original] —— canBoatInFluid 的返回值
                            super.visitInsn(Opcodes.DUP);                            // [original, original]
                            super.visitVarInsn(Opcodes.ALOAD, 0);                    // [original, original, this(boat)]
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/dual/FabricBoatBridge",
                                    "modifyCanBoat",
                                    "(ZLjava/lang/Object;)Z",
                                    false);                                          // [modified]
                            // 栈: [modified] —— 后续的 ifeq/ifne 基于修正后的结果
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] injectMixinClassNodeHook(byte[] input) {
        var reader = new ClassReader(input);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                var mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"getClassNode".equals(name)) {
                    return mv;
                }
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ARETURN) {
                            // 栈顶 = ClassNode；slot1 = className
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/mcloader/compat/mixin/MixinClassNodeBridge",
                                    "rewrite",
                                    "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/String;)"
                                            + "Lorg/objectweb/asm/tree/ClassNode;",
                                    false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
