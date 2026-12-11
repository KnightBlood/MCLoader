package dev.mcloader.compat.mixin;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 Fabric mod 的 mixin 配置注册进 NeoForge 已有的 Mixin 服务。
 *
 * <p>纯逻辑，不碰 Mixin 与 FML 的类，因此可以独立验证 env 过滤、缺失文件、重复声明等分支。
 *
 * <h2>时序约束（实测自 FMLLoader）</h2>
 * {@code new MixinFacade()} 在 {@code createClassProcessorSet()} 之前执行，此时 Mixin 已在
 * {@code Phase.PREINIT}；而 {@code MixinFacade.finishInitialization()} 在 TCL 建好之后才调用
 * {@code addMixins()}。所以桥接放在 {@code ClassProcessorProvider.createProcessors()} 里是安全的：
 * 它晚于 MixinFacade 构造、早于 {@code gotoPhase(INIT/DEFAULT)}。
 *
 * <p>另一个坑：{@code finishInitialization} 的注释明确说 Mixin 通过 TCL 找配置。
 * 但 {@code FMLMixinService.getResourceAsStream()} 会**先查** {@code mixinConfigContents} 映射，
 * 所以只要先调用 {@code addMixinConfigContent(name, bytes)}（由 {@link MixinConfigSink} 的实现负责），
 * 就不需要 TCL 已经切换。
 */
public final class FabricMixinConfigBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    /**
     * 显式 opt-out 列表。NeoForge 对部分 vanilla 方法做了签名/字节码补丁，
     * 少数 Fabric API mixin 的注入点会因此消失；默认仍然严格失败，只有列出的配置被降级为可选。
     */
    public static final String OPTIONAL_CONFIGS = "mcloader.optionalMixinConfigs";

    /** 逗号分隔的 mixin 类名；只跳过指定 mixin，保留同一配置里的其他成员。 */
    public static final String DISABLED_MIXIN_CLASSES = "mcloader.disabledMixinClasses";

    /**
     * 默认就跳过的 Fabric mixin（{@link #DISABLED_MIXIN_CLASSES} 的属性值会追加在它后面）。
     *
     * <h2>为什么 {@code fabric-creative-tab-api-v1} 的三处必须让位</h2>
     * NeoForge 自带创造页分页：{@code CreativeModeInventoryScreen} 被补丁加入
     * {@code pages}/{@code currentPage}，{@code CreativeTabsScreenPage} 每 10 个页签一页，
     * 并在窗口上方画 {@code < 1/2 >} 导航。Fabric 的同一模块在客户端又实现了一套分页：
     * <ul>
     *   <li>{@code CreativeModeTabsMixin#paginateTabs} 在 {@code buildAllTabContents} 末尾
     *       改写所有非原版页签的 {@code row}/{@code column}，并取消 {@code validate}；</li>
     *   <li>{@code CreativeModeInventoryScreenMixin} 在 {@code init} 里塞自己的
     *       {@code nextPageButton}/{@code previousPageButton}，并把 {@code CreativeModeTabs.tabs()}
     *       换成"本页页签"。</li>
     * </ul>
     *
     * <p>两套同时生效的后果实测（dual99 / 用户截图）：
     * <ol>
     *   <li>窗口上方出现 NeoForge 的箭头，窗口右上角又出现 Fabric 的箭头——两套翻页控件；</li>
     *   <li>更致命的是 Fabric 的 {@code extractTabButton} / {@code checkTabClicked} / {@code selectTab}
     *       注入都以它自己的静态 {@code currentPage} 为准，而那个字段只由它自己的按钮更新。
     *       NeoForge 第 2 页上的 mod 页签于是被判成"不可见"：渲染被 {@code ci.cancel()}、
     *       点击返回 false、{@code selectTab} 也被取消——页签画不出来也点不动。</li>
     * </ol>
     *
     * <p>ForgifiedFabricAPI 对同一模块的处理就是删掉这三处
     * （{@code vendor/ffapi/fabric-creative-tab-api-v1} 的 mixins.json 少了
     * {@code CreativeModeTabAccessor}/{@code CreativeModeTabsMixin}，客户端 mixin 改成直接委托
     * NeoForge 的 {@code pages}）。这里对齐同一策略，并由工具自带的
     * {@code mcloader-ffapi-creativetab.mixins.json} 把 {@code FabricCreativeModeInventoryScreen}
     * 的实现补回来——所以是"换成 NeoForge 的实现"，不是丢掉能力。
     *
     * <p>{@code validate()} 只在 {@code Bootstrap.bootStrap()} 里调用一次，
     * 那时 mod 页签还没注册，因此取消它并不承担"防重复位置"的职责，删掉是安全的。
     */
    public static final String DEFAULT_DISABLED_MIXIN_CLASSES =
            "CreativeModeInventoryScreenMixin,CreativeModeTabsMixin,CreativeModeTabAccessor,"
                    // 见 FabricBlockStateModelCodecBridge：Fabric 用它把 BlockStateModel.Unbaked.CODEC
                    // 整个换成只认 "fabric:type" 的 codec，NeoForge 的 "type" 分发被绕过，
                    // AE2 的 {"type":"ae2:crafting_cube"} 全部解析失败（紫黑格）。
                    // 改为在 NeoForge 的 codec 上串一层 fabric:type 分支。
                    + "BlockStateModelUnbakedMixin,"
                    // fabric-data-generation-api-v1 的客户端三个 mixin 只服务 runDatagen。
                    // 26.3 重构了 ModelProvider（registerModels 不再由 run 直接调用），
                    // @Inject 的 target 扫到 0 处 → InjectionError → 整个客户端起不来。
                    // 实测触发路径：Millénaire 订阅了 NeoForge 的 GatherDataEvent，
                    // AutomaticEventSubscriber 解析它的事件方法时把 ModelProvider 拉了起来，
                    // 于是"本该只在 datagen 出现的类"在正常游戏里被加载。
                    // 运行时这条链路一次都不会走（本层也没有 fabric-datagen 启动入口），
                    // 所以让位不损失任何游戏内能力。
                    + "ModelProviderMixin,ModelProviderBlockStateGeneratorCollectorMixin,"
                    + "ModelProviderItemInfoCollectorMixin";

    /**
     * 诊断开关：把所有 Fabric mixin 配置降级为 {@code required: false}，
     * 让 Mixin 在单个 handler 注入失败时只记 WARN 而不中止。
     *
     * <h2>为什么需要它</h2>
     * Mixin 默认在第一个 {@code InjectionError} 就抛 {@code MixinApplyError}，整个启动直接失败。
     * 想弄清"到底有多少个注入点因为 NeoForge 的 patch 而悬空"，一个一个试要跑几十次；
     * 打开这个开关跑一次就能拿到完整清单。
     *
     * <p>证据：{@code MixinApplicatorStandard.apply()} 里 per-mixin 的 catch 分支是
     * {@code if (current.isRequired()) throw ex; else context.addSuppressed(ex)}，
     * 而 {@code MixinInfo.isRequired()} 直接返回 {@code parent.isRequired()}（即配置级 required）。
     * 所以配置级 {@code required:false} 足以让失败变成"可跳过"。
     *
     * <p><b>只能用于诊断</b>：被抑制的 mixin 会留下半注入的目标类，运行期行为不可信。
     * 正常启动必须关掉它，让失败重新变致命。
     */
    public static final String COLLECT_ERRORS = "mcloader.mixinCollectErrors";

    private FabricMixinConfigBridge() {}

    public record BridgeResult(List<String> registered, List<String> errors) {
        public BridgeResult {
            registered = List.copyOf(registered);
            errors = List.copyOf(errors);
        }
    }

    /**
     * @param side 实际运行侧，不能传 {@link Env#UNIVERSAL}
     */
    public static BridgeResult apply(List<FabricMod> mods, MixinConfigSink sink, Env side) {
        if (side == Env.UNIVERSAL) {
            throw new IllegalArgumentException("side must be CLIENT or SERVER");
        }

        var registered = new ArrayList<String>();
        var errors = new ArrayList<String>();
        var seen = new HashSet<String>();

        for (var mod : mods) {
            FabricMetadata metadata;
            try {
                metadata = FabricModParser.parse(mod);
            } catch (RuntimeException e) {
                errors.add("mod " + mod.id() + ": " + e.getMessage());
                continue;
            }
            if (!metadata.environment().matches(side)) {
                continue;
            }

            for (var entry : metadata.mixins()) {
                if (!entry.environment().matches(side)) {
                    continue;
                }

                var content = mod.file(entry.config());
                if (content == null) {
                    errors.add("mod " + mod.id() + ": mixin config '" + entry.config() + "' is missing");
                    continue;
                }

                // 多个 mod 可能共用同一个 config；只注册一次，但保留所有声明者的 mod id
                if (!seen.add(entry.config())) {
                    continue;
                }

                try {
                    var effective = applyConfigOverrides(entry.config(), content);
                    sink.register(entry.config(), effective, mod.id());
                    registered.add(entry.config() + " (" + mod.id() + ")");
                } catch (RuntimeException e) {
                    errors.add("mod " + mod.id() + ": failed to register '" + entry.config() + "': " + e.getMessage());
                }
            }
        }

        return new BridgeResult(registered, errors);
    }

    private static byte[] applyConfigOverrides(String configName, byte[] content) {
        var configured = System.getProperty(OPTIONAL_CONFIGS, "");
        // 默认让位清单 + 属性追加：默认项不是"用户开关"，而是"与 NeoForge 自带实现重复、
        // 保留就会打架"的固定清单，所以永远生效。
        var disabledClasses = mergeDisabled(System.getProperty(DISABLED_MIXIN_CLASSES, ""));
        var collectErrors = Boolean.getBoolean(COLLECT_ERRORS);

        var configDisabled = false;
        for (var name : configured.split(",")) {
            var candidate = name.trim();
            if ("*".equals(candidate) || configName.equals(candidate)) {
                configDisabled = true;
                break;
            }
        }

        try {
            var root = JsonParser.parseString(new String(content, StandardCharsets.UTF_8)).getAsJsonObject();
            var changed = false;
            if (configDisabled) {
                root.addProperty("required", false);
                // 只把 required 改成 false 不够：mixin 仍然会应用，只是失败不致命。
                // 显式列出的配置必须整个跳过。
                for (var key : new String[] {"mixins", "client", "server", "common"}) {
                    root.add(key, new com.google.gson.JsonArray());
                }
                LOGGER.warn("mixin config '{}' is explicitly disabled for this NeoForge game layer", configName);
                changed = true;
            } else {
                var removed = new ArrayList<String>();
                for (var key : new String[] {"mixins", "client", "server", "common"}) {
                    var array = root.getAsJsonArray(key);
                    if (array == null) {
                        continue;
                    }
                    var kept = new com.google.gson.JsonArray();
                    for (var element : array) {
                        var simple = simpleName(element.getAsString());
                        if (isDisabled(simple, disabledClasses)) {
                            removed.add(simple);
                        } else {
                            kept.add(element);
                        }
                    }
                    root.add(key, kept);
                }
                if (!removed.isEmpty()) {
                    LOGGER.warn("mixin config '{}' skipped classes: {} (superseded by NeoForge's own implementation)",
                            configName, removed);
                    changed = true;
                }
            }
            if (collectErrors && !configDisabled) {
                // 诊断模式：失败只记 WARN，一次启动就能拿到全部悬空注入点。
                root.addProperty("required", false);
                changed = true;
            }
            if (!changed) {
                return content;
            }
            return new Gson().toJson(root).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot apply overrides to mixin config " + configName, e);
        }
    }

    private static String mergeDisabled(String extra) {
        if (extra == null || extra.isBlank()) {
            return DEFAULT_DISABLED_MIXIN_CLASSES;
        }
        return DEFAULT_DISABLED_MIXIN_CLASSES + "," + extra;
    }

    private static String simpleName(String name) {
        var dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    private static boolean isDisabled(String simple, String configured) {
        for (var name : configured.split(",")) {
            if (simple.equals(name.trim())) {
                return true;
            }
        }
        return false;
    }

    /** 供 AW 侧复用：从同一个 mod 模型里取出 accessWidener 路径与内容。 */
    public record WidenerResource(String source, byte[] content) {}

    public static List<WidenerResource> wideners(List<FabricMod> mods, Env side) {
        var out = new ArrayList<WidenerResource>();
        for (var mod : mods) {
            FabricMetadata metadata;
            try {
                metadata = FabricModParser.parse(mod);
            } catch (RuntimeException e) {
                continue; // 错误由 Mixin 桥的 apply() 报告，避免重复日志
            }
            if (!metadata.environment().matches(side)) {
                continue;
            }
            var paths = new ArrayList<String>();
            if (metadata.accessWidener() != null) {
                paths.add(metadata.accessWidener());
            }
            if (metadata.classTweaker() != null && !paths.contains(metadata.classTweaker())) {
                paths.add(metadata.classTweaker());
            }
            for (var path : paths) {
                var content = mod.file(path);
                if (content == null) {
                    out.add(new WidenerResource(mod.id() + "!" + path, new byte[0]));
                } else {
                    out.add(new WidenerResource(mod.id() + "!" + path, content));
                }
            }
        }
        return out;
    }
}
