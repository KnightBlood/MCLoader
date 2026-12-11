package dev.mcloader.compat;

import dev.mcloader.compat.aw.AccessWidenerFile;
import dev.mcloader.compat.aw.AccessWidenerParser;
import dev.mcloader.compat.aw.FabricAccessWidenerProcessor;
import dev.mcloader.compat.aw.ModAccessWidenerSource;
import dev.mcloader.compat.mixin.Env;
import dev.mcloader.compat.mixin.FabricMixinConfigBridge;
import dev.mcloader.compat.mixin.FabricMod;
import dev.mcloader.compat.mixin.FabricModParser;
import dev.mcloader.compat.mixin.FabricModSource;
import dev.mcloader.compat.mixin.FmlMixinConfigSink;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;
import net.neoforged.neoforgespi.transformation.ClassProcessorProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通过 {@code META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider}
 * 注册处理器，并在同一时机完成 Mixin 配置桥接。
 *
 * <p>用 {@link ClassProcessorProvider} 而不是直接注册 {@code ClassProcessor}：
 * 没有 Fabric mod 时完全不往图里加节点，纯 NeoForge 场景的管线一点不变。
 *
 * <p>时序：本方法由 {@code FMLLoader.createClassProcessorSet()} 调用，
 * 晚于 {@code new MixinFacade()}（Mixin 已 {@code PREINIT}），
 * 早于 {@code mixinFacade.finishInitialization()}（{@code gotoPhase(INIT/DEFAULT)}）。
 * 配置必须在这个窗口里注册完。
 */
public final class DualLoaderProcessorProvider implements ClassProcessorProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");
    private static volatile Set<String> bridgedModIds = Set.of();

    /** 工具为早期 Mixin/AW 桥预读到的 Fabric mod id，供启动期对账。 */
    public static Set<String> bridgedModIds() {
        return bridgedModIds;
    }

    /**
     * 注册工具 jar 自带的补充 mixin 配置。
     *
     * <p>现状：FabrifiedFabricAPI 用三个 mixin 把 Fabric 的 ExtendedMenuProvider
     * 桥进 NeoForge 的 openMenu(2 参)（vendor/ffapi/fabric-menu-api-v1）。这里引入其中的
     * {@code ServerPlayerMixin}（独立包名，避免与 fabric-api jar 里的同名类争抢——
     * mixin 引擎按 config 所属 container 读字节码，同名遮蔽不生效，已实测）。
     * {@code MenuProviderMixin} 不引入：NeoForge 已让 MenuProvider 实现
     * IMenuProviderExtension，重复注入同一接口有冲突风险。
     *
     * <p>config 内容从本 jar 资源读取，经 {@link FmlMixinConfigSink} 的内容映射注册，
     * mixin 类字节码则由 TCL 从工具 jar（system classpath）读取。
     */
    private void registerToolOwnedMixins(Env side) {
        registerToolOwnedMixin("mcloader-ffapi-menu.mixins.json");
        if (side == Env.CLIENT) {
            // 客户端独有：把 FabricCreativeModeInventoryScreen 架到 NeoForge 的 pages 上。
            // 服务端注册会让 mixin 去解析客户端类，没有意义。
            registerToolOwnedMixin("mcloader-ffapi-creativetab.mixins.json");
            // 客户端独有：blockstate 模型 codec 串接（Fabric 的 fabric:type + NeoForge 的 type）。
            registerToolOwnedMixin("mcloader-ffapi-modelloading.mixins.json");
            // 客户端独有：修 Fabric Indigo（AltModelBlockRendererImpl）丢世界上下文的问题。
            // 不修的话 AE2 线缆这类 DynamicBlockStateModel 拿不到 CableBusRenderState，
            // 几何全丢、画面完全不可见且无日志。
            registerToolOwnedMixin("mcloader-ffapi-renderer.mixins.json");
            // 诊断探针：只在 -Dmcloader.diag.cable=true 时打印，默认零行为。
            // 目标类是 AE2 的 CableBusModel（require=0，没装 AE2 也不会报错）。
            registerToolOwnedMixin("mcloader-diag-cable.mixins.json");
        }
    }

    private void registerToolOwnedMixin(String configName) {
        try (var in = getClass().getResourceAsStream("/" + configName)) {
            if (in == null) {
                LOGGER.error("Tool-owned mixin config '{}' is missing from the tool jar", configName);
                return;
            }
            var sink = new FmlMixinConfigSink();
            sink.register(configName, in.readAllBytes(), "mcloader");
            LOGGER.info("Registered tool-owned mixin config {}", configName);
        } catch (Exception e) {
            LOGGER.error("Failed to register tool-owned mixin config '{}'", configName, e);
        }
    }

    @Override
    public void createProcessors(Context context, Collector collector) {
        LOGGER.info("createProcessors invoked (ServiceLoader discovery from launch classloader)");
        // 此时 log4j2 已绑定；补打 remap 表规模（ToolAgent 类加载期太早，slf4j 还是 NOP）
        LOGGER.info("injection remap table: {} rule(s)", dev.mcloader.compat.ToolAgent.remapRuleCount());
        var mods = new ArrayList<FabricMod>();
        for (var source : ServiceLoader.load(FabricModSource.class, getClass().getClassLoader())) {
            try {
                mods.addAll(source.discover());
            } catch (RuntimeException e) {
                LOGGER.error("Fabric mod source {} failed", source.getClass().getName(), e);
            }
        }
        var side = currentSide();
        bridgedModIds = mods.stream()
                .filter(mod -> {
                    try {
                        return FabricModParser.parse(mod).environment().matches(side);
                    } catch (RuntimeException e) {
                        return true; // 元数据错误由 Mixin 桥报告，不让对账掩盖原始错误
                    }
                })
                .map(FabricMod::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        // Mixin 配置桥。必须先于 AW 处理器构造：配置错误应当让启动直接失败，
        // 而不是等某个类被加载时才以 NoSuchFieldError 的形式炸出来。
        if (!mods.isEmpty()) {
            var result = FabricMixinConfigBridge.apply(mods, new FmlMixinConfigSink(), side);
            for (var registered : result.registered()) {
                LOGGER.info("Registered Fabric mixin config {}", registered);
            }
            for (var error : result.errors()) {
                LOGGER.error("Fabric mixin config: {}", error);
            }
            registerToolOwnedMixins(side);
        }

        // AW 来源有两条：Fabric mod 的 accessWidener 字段，以及独立的 AW 发现源。
        // 用 source 名去重，避免同一个文件被施加两次。
        var bySource = new LinkedHashMap<String, AccessWidenerFile>();
        var disabledWideners = disabledWideners();
        for (var resource : FabricMixinConfigBridge.wideners(mods, side)) {
            if (disabledWideners.stream().anyMatch(spec -> resource.source().equals(spec)
                    || resource.source().endsWith("/" + spec)
                    || resource.source().endsWith("!" + spec))) {
                LOGGER.warn("Access widener/classTweaker {} is explicitly disabled for this NeoForge game layer",
                        resource.source());
                continue;
            }
            if (resource.content().length == 0) {
                LOGGER.error("Access widener {} declared by Fabric mod is missing", resource.source());
                continue;
            }
            try (var in = new ByteArrayInputStream(resource.content())) {
                var file = AccessWidenerParser.parse(resource.source(), new InputStreamReader(in, StandardCharsets.UTF_8));
                var filtered = filterEntries(file);
                if (filtered != null) {
                    bySource.putIfAbsent(filtered.source(), filtered);
                }
            } catch (Exception e) {
                LOGGER.error("Failed to parse access widener {}", resource.source(), e);
            }
        }
        for (var source : ServiceLoader.load(ModAccessWidenerSource.class, getClass().getClassLoader())) {
            try {
                for (var file : source.discover()) {
                    bySource.putIfAbsent(file.source(), file);
                }
            } catch (RuntimeException e) {
                LOGGER.error("Access widener source {} failed", source.getClass().getName(), e);
            }
        }

        if (bySource.isEmpty()) {
            return;
        }

        var files = new ArrayList<>(bySource.values());
        var processor = new FabricAccessWidenerProcessor(files);

        // 命名空间不兼容必须显式报错。静默忽略 = 运行期 NoSuchFieldError，而堆栈会指向被 mixin 的类，
        // 排查成本高一个数量级。
        for (var rejected : processor.rejectedFiles()) {
            LOGGER.error(
                    "Access widener {} declares namespace '{}'; only official/named are usable on 26.3 "
                            + "(intermediary-target mods predate the unobfuscated jars and cannot be ported at runtime)",
                    rejected.source(), rejected.namespace());
        }

        LOGGER.info("Registering fabric_access_widener with {} entries from {} file(s)",
                processor.entryCount(), files.size());
        collector.add(processor);
    }

    /**
     * 条目级过滤：{@code mcloader.disabledAccessWidenerEntries} 里列出的条目会被剔除，
     * 同一文件里其余条目照常施加。
     *
     * <p>为什么需要它：整份禁用一个 classTweaker 会连累同文件里无关的条目。
     * 例：fabric-biome-api-v1.classtweaker 里只有 {@code Biome.climateSettings}
     * 与 NeoForge coremod {@code ReplaceFieldWithGetterAccess} 冲突，但
     * {@code BiomeGenerationSettings.features} 是 fabric-biome-api 正常运行所必需的
     * （缺了会抛 IllegaalAccessError: tried to access private field features）。
     *
     * <p>匹配形式：{@code owner#name}（如
     * {@code net/minecraft/world/level/biome/Biome#climateSettings}），
     * 用 {@code #} 而不是 {@code .} 分隔，避免和类内部名的斜杠混淆。
     *
     * @return 过滤后的文件；全部条目被剔除时返回 {@code null}
     */
    private static AccessWidenerFile filterEntries(AccessWidenerFile file) {
        var specs = disabledWidenerEntries();
        var kept = new ArrayList<dev.mcloader.compat.aw.AccessWidenerEntry>();
        var removed = new ArrayList<String>();
        var retargeted = new ArrayList<String>();
        for (var entry : file.entries()) {
            var key = entry.owner() + "#" + entry.name();
            if (specs.contains(key)) {
                removed.add(key);
                continue;
            }
            var moved = retargetInterfaceInjection(entry);
            if (moved != null) {
                retargeted.add(entry.owner() + " -> " + moved.owner() + " (" + entry.name() + ")");
                kept.add(moved);
            } else {
                kept.add(entry);
            }
        }
        if (removed.isEmpty() && retargeted.isEmpty()) {
            return file;
        }
        if (!removed.isEmpty()) {
            LOGGER.warn("Access widener {}: skipped {} conflicting entr{} {}",
                    file.source(), removed.size(), removed.size() == 1 ? "y" : "ies", removed);
        }
        if (!retargeted.isEmpty()) {
            LOGGER.info("Access widener {}: retargeted {} interface injection(s) {}",
                    file.source(), retargeted.size(), retargeted);
        }
        if (kept.isEmpty()) {
            return null;
        }
        return new AccessWidenerFile(file.source(), file.version(), file.namespace(), kept);
    }

    /**
     * 把 {@code transitive-inject-interface} 的目标从原版类改挂到 NeoForge 的扩展接口上。
     *
     * <h2>为什么必须改</h2>
     * {@code fabric-block-api-v1.classtweaker} 原本写的是：
     * <pre>
     * transitive-inject-interface net/minecraft/world/level/block/Block             .../FabricBlock
     * transitive-inject-interface net/minecraft/world/level/block/state/BlockState  .../FabricBlockState
     * </pre>
     * NeoForge 的补丁让 {@code Block} 实现 {@code IBlockExtension}、{@code BlockState} 实现
     * {@code IBlockStateExtension}，而这两对接口**互不相关**却各自声明了同签名的 default：
     * <pre>
     * IBlockExtension.getAppearance(BlockState, BlockAndLightGetter, BlockPos, Direction, BlockState, BlockPos)
     * FabricBlock.getAppearance(BlockState, BlockAndLightGetter, BlockPos, Direction, BlockState, BlockPos)
     * </pre>
     * 于是 JVM 解析该方法时直接抛
     * {@code IncompatibleClassChangeError: Conflicting default methods}。
     * 实测触发点：AE2 的 {@code FacadeBuilder#collectFacadePartsInternal} 一调
     * {@code BlockState.getAppearance} 客户端就崩——任何调用方都会踩到，与 AE2 无关。
     *
     * <h2>改挂之后为什么就好了</h2>
     * 注入到 {@code IBlockExtension}/{@code IBlockStateExtension} 之后，Fabric 的接口成了
     * NeoForge 扩展接口的**父接口**。子接口自己的 default 覆盖父接口的，成为 most specific，
     * 歧义消失；而 {@code Block}/{@code BlockState} 通过
     * {@code implements IBlockExtension}/{@code IBlockStateExtension} 依旧拿到 Fabric 接口，
     * API 一点没少。
     *
     * <p>这就是 ForgifiedFabricAPI 的做法：它的 {@code fabric-block-api-v1.classtweaker}
     * 正是把这两行的目标换成了 NeoForge 的扩展接口。
     *
     * <p>为什么不用"再加一个 {@code @Mixin(IBlockExtension.class) interface X extends FabricBlock}”
     * 的写法（FFAPI 另外还配了这两个 mixin）：实测 dual101 启动直接
     * {@code NoClassDefFoundError: net/fabricmc/fabric/api/block/v1/FabricBlock}。
     * FML 的 {@code TransformerClassWriter.computeHierarchy} 会用 **app loader** 去
     * {@code Class.forName} 我们的 mixin 类，而 app loader 只能看到工具 jar，看不到
     * fabric-api 的内嵌模块，于是定义该 mixin 时解析父接口失败。
     * 走 AW 改挂是纯字节码层面的接口注入，不引入"工具 jar 里的类引用 fabric-api 类型"的层级，
     * 因此没有这个坑。
     */
    private static dev.mcloader.compat.aw.AccessWidenerEntry retargetInterfaceInjection(
            dev.mcloader.compat.aw.AccessWidenerEntry entry) {
        if (entry.kind() != dev.mcloader.compat.aw.AccessWidenerEntry.Kind.INTERFACE) {
            return null;
        }
        var target = INTERFACE_INJECTION_RETARGET.get(entry.owner() + " " + entry.name());
        if (target == null) {
            return null;
        }
        return new dev.mcloader.compat.aw.AccessWidenerEntry(
                entry.kind(), entry.access(), entry.transitive(), target, entry.name(), entry.descriptor());
    }

    /** 键是 {@code 原目标类 注入的接口}，值是改挂后的目标类。 */
    private static final Map<String, String> INTERFACE_INJECTION_RETARGET = Map.of(
            "net/minecraft/world/level/block/Block net/fabricmc/fabric/api/block/v1/FabricBlock",
            "net/neoforged/neoforge/common/extensions/IBlockExtension",
            "net/minecraft/world/level/block/state/BlockState net/fabricmc/fabric/api/block/v1/FabricBlockState",
            "net/neoforged/neoforge/common/extensions/IBlockStateExtension");

    /** 逗号分隔的 {@code owner#name}。 */
    private static Set<String> disabledWidenerEntries() {
        var configured = System.getProperty("mcloader.disabledAccessWidenerEntries", "");
        if (configured.isBlank()) {
            return Set.of();
        }
        var out = new HashSet<String>();
        for (var value : configured.split(",")) {
            if (!value.isBlank()) {
                out.add(value.trim());
            }
        }
        return out;
    }

    /** 逗号分隔的 {@code modId!path}；用于跳过来宾加载器与 NeoForge coremod 语义冲突的条目。 */
    private static Set<String> disabledWideners() {
        var configured = System.getProperty("mcloader.disabledAccessWideners", "");
        if (configured.isBlank()) {
            return Set.of();
        }
        var out = new HashSet<String>();
        for (var value : configured.split(",")) {
            if (!value.isBlank()) {
                out.add(value.trim());
            }
        }
        return out;
    }

    /** 反射取 FML 的 Dist，避免本模块编译期依赖 fancymodloader。 */
    private static Env currentSide() {
        try {
            var loaderClass = Class.forName("net.neoforged.fml.loading.FMLLoader");
            var current = loaderClass.getMethod("getCurrent").invoke(null);
            var dist = current.getClass().getMethod("getDist").invoke(current);
            return String.valueOf(dist).contains("SERVER") ? Env.SERVER : Env.CLIENT;
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("Could not determine current dist, assuming CLIENT", e);
            return Env.CLIENT;
        }
    }
}
