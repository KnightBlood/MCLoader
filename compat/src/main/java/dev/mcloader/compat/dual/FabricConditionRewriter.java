package dev.mcloader.compat.dual;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 Fabric 的 {@code fabric:load_conditions} 转写成 NeoForge 的 {@code neoforge:conditions}。
 *
 * <h2>为什么需要这一层</h2>
 * fabric-resource-conditions 的实现方式是给 {@code RegistryLoadTask$PendingRegistration.loadFromResource}
 * 注入回调，在反序列化前判断条件、条件不满足就返回 SKIPPED 标记。
 *
 * <p>NeoForge 26.3 把同一个方法改写成了自己的条件系统：
 * <pre>
 * var codec = ConditionalOps.createConditionalCodec(NeoForgeExtraCodecs.decodeOnly(decoder));
 * var result = codec.parse(registryOps, json).getOrThrow();
 * if (result.isEmpty()) return Either.right(SKIPPED_CONDITIONAL_ELEMENT_MARKER);
 * </pre>
 * 也就是说**功能已经原生存在，只是 JSON 用的是 {@code neoforge:conditions} 这个 key**。
 * 因此 Fabric 的 mixin 找不到注入点（`Scanned 0 target(s)`）——它不是"坏了"，而是被原生实现取代了。
 *
 * <h2>这个类做什么</h2>
 * 在资源被 NeoForge 读取前，把 {@code fabric:load_conditions} 数组翻译成等价的
 * {@code neoforge:conditions} 数组，然后删掉原字段。这样：
 * <ul>
 *   <li>不需要注入任何方法，不受 NeoForge 补丁影响；</li>
 *   <li>真实 mod 的条件加载语义（TechReborn 的 {@code all_mods_loaded: [ae2]}）继续生效；</li>
 *   <li>不需要启用那条注入不上的 Fabric mixin。</li>
 * </ul>
 *
 * <h2>映射表</h2>
 * <pre>
 * fabric:all_mods_loaded  [a,b]  -> {type: "and", values: [{type: mod_loaded, modid: a}, ...]}
 * fabric:any_mods_loaded  [a,b]  -> {type: "or",  values: [...]}
 * fabric:mod_loaded       a      -> {type: "mod_loaded", modid: a}
 * fabric:not              c      -> {type: "not", value: &lt;c&gt;}
 * fabric:tags_populated   [...]  -> {type: "not", value: {type: "tag_empty", tag: ...}}（逐个 and）
 * fabric:features_enabled [...]  -> 交给 feature flags（NeoForge 有同名条件）
 * fabric:registry_contains [...]  -> 无直接对应，降级为 always + 告警
 * </pre>
 */
public final class FabricConditionRewriter {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");

    public static final String FABRIC_KEY = "fabric:load_conditions";
    public static final String NEOFORGE_KEY = "neoforge:conditions";

    private FabricConditionRewriter() {}

    /**
     * @param json 原始资源 JSON 文本
     * @return 转写后的 JSON；没有 Fabric 条件时原样返回
     */
    public static String rewrite(String json) {
        if (json == null || !json.contains("fabric:")) {
            return json;
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            return json; // 不是合法 JSON，交给上层原本的报错逻辑
        }
        var rewritten = rewriteElement(parsed);
        return rewritten == parsed ? json : rewritten.toString();
    }

    /**
     * 直接作用于已解析的 {@code JsonElement}，供 agent 在
     * {@code RegistryLoadTask$PendingRegistration.loadFromResource} 里调用
     * （那里已经用 {@code StrictJsonParser} 解析过一次，避免重复解析）。
     *
     * @return 同一个实例表示"无需改动"；否则返回新的对象
     */
    public static JsonElement rewriteElement(JsonElement parsed) {
        if (parsed == null || !parsed.isJsonObject()) {
            return parsed;
        }
        var root = parsed.getAsJsonObject();
        var fabricConditions = root.get(FABRIC_KEY);
        if (fabricConditions == null) {
            return parsed;
        }

        var converted = convertArray(fabricConditions);
        if (converted.isEmpty()) {
            root.remove(FABRIC_KEY);
            return root;
        }

        // 已经有 neoforge:conditions 时做 and 合并，避免覆盖 NeoForge mod 自己的条件
        var existing = root.get(NEOFORGE_KEY);
        if (existing != null && existing.isJsonArray()) {
            var merged = new JsonArray();
            merged.add(wrapAll(converted));
            merged.add(wrapAll(existing.getAsJsonArray()));
            root.add(NEOFORGE_KEY, merged);
        } else {
            root.add(NEOFORGE_KEY, converted);
        }
        root.remove(FABRIC_KEY);
        return root;
    }

    /** 把 Fabric 条件数组逐条翻译；无法翻译的条目降级为 always。 */
    private static JsonArray convertArray(JsonElement element) {
        var out = new JsonArray();
        if (element.isJsonArray()) {
            for (var entry : element.getAsJsonArray()) {
                var converted = convertOne(entry);
                if (converted != null) {
                    out.add(converted);
                }
            }
        } else {
            var converted = convertOne(element);
            if (converted != null) {
                out.add(converted);
            }
        }
        return out;
    }

    private static JsonElement convertOne(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        var condition = element.getAsJsonObject();
        var type = string(condition, "condition");
        if (type == null) {
            return null;
        }
        var id = type.contains(":") ? type.substring(type.indexOf(':') + 1) : type;

        // 已知映射：转写成 NeoForge 等价条件，交给 NeoForge 原生条件系统求值。
        var mapped = switch (id) {
            case "all_mods_loaded" -> combine("and", values(condition), "mod_loaded");
            case "any_mods_loaded" -> combine("or", values(condition), "mod_loaded");
            case "mod_loaded" -> modLoaded(string(condition, "modid"));
            case "not" -> not(convertOne(condition.get("value")));
            case "tags_populated" -> tagsPopulated(condition);
            case "features_enabled" -> featuresEnabled(condition);
            case "true", "always" -> always();
            case "false", "never" -> never();
            default -> null;
        };
        if (mapped != null) {
            return mapped;
        }

        // 未知条件（mod 自定义，如 techreborn:worldgen_config）：
        // 不能降级成 always——那会把"配置里关闭的矿石生成"错误地全部打开。
        // 正确语义：用 Fabric 的 ResourceCondition.CODEC 反序列化（mod 注册过类型，
        // 入口点阶段已执行），调用 test(lookup)，把结果固化成 always/never。
        return evaluateFabricNative(condition);
    }

    /**
     * 就地求值 Fabric 自定义条件。
     *
     * <p>lookup 固定传 null：TechReborn 的 worldgen_config 只读本地配置文件，
     * 不依赖 registry。依赖 registry 的自定义条件将来需要真正的 RegistryInfoLookup。
     */
    private static JsonElement evaluateFabricNative(JsonElement condition) {
        try {
            var cl = Thread.currentThread().getContextClassLoader();
            var rcClass = Class.forName(
                    "net.fabricmc.fabric.api.resource.conditions.v1.ResourceCondition", true, cl);
            var codec = rcClass.getField("CODEC").get(null);

            var jsonOps = Class.forName("com.mojang.serialization.JsonOps", true, cl)
                    .getField("INSTANCE").get(null);
            var parse = codec.getClass().getMethod(
                    "parse", Class.forName("com.mojang.serialization.DynamicOps", true, cl), Object.class);
            var dataResult = parse.invoke(codec, jsonOps, condition);

            var partial = dataResult.getClass()
                    .getMethod("resultOrPartial", java.util.function.Consumer.class)
                    .invoke(dataResult, (java.util.function.Consumer<Object>) error ->
                            LOGGER.warn("fabric condition parse error: {}", error));
            if (partial instanceof java.util.Optional<?> optional && optional.isPresent()
                    && rcClass.isInstance(optional.get())) {
                var test = rcClass.getMethod("test",
                        Class.forName("net.minecraft.resources.RegistryOps$RegistryInfoLookup", true, cl));
                boolean pass = Boolean.TRUE.equals(test.invoke(optional.get(), new Object[] {null}));
                LOGGER.debug("fabric native condition {} -> {}", condition, pass);
                return pass ? always() : never();
            }
            LOGGER.warn("fabric condition {} did not parse; keeping element (treated as always)", condition);
            return always();
        } catch (Throwable t) {
            LOGGER.warn("fabric native condition evaluation failed ({}); keeping element",
                    t.toString());
            return always();
        }
    }

    private static JsonElement combine(String op, List<String> values, String leafType) {
        if (values.isEmpty()) {
            return always();
        }
        if (values.size() == 1) {
            return modLoaded(values.get(0));
        }
        var array = new JsonArray();
        for (var value : values) {
            array.add(modLoaded(value));
        }
        var node = new JsonObject();
        node.addProperty("type", op);
        node.add("values", array);
        return node;
    }

    private static JsonElement modLoaded(String modId) {
        var node = new JsonObject();
        node.addProperty("type", "neoforge:mod_loaded");
        node.addProperty("modid", modId);
        return node;
    }

    private static JsonElement not(JsonElement inner) {
        if (inner == null) {
            return always();
        }
        var node = new JsonObject();
        node.addProperty("type", "neoforge:not");
        node.add("value", inner);
        return node;
    }

    /**
     * Fabric 的 {@code tags_populated} 语义是"这些标签都非空"。
     * NeoForge 只有 {@code tag_empty}，所以取 not。
     */
    private static JsonElement tagsPopulated(JsonObject condition) {
        var tags = new JsonArray();
        var values = condition.get("values");
        if (values != null) {
            if (values.isJsonArray()) {
                tags.addAll(values.getAsJsonArray());
            } else {
                tags.add(values);
            }
        }
        if (tags.isEmpty()) {
            return always();
        }
        var ands = new JsonArray();
        for (var tag : tags) {
            var tagEmpty = new JsonObject();
            tagEmpty.addProperty("type", "neoforge:tag_empty");
            tagEmpty.add("tag", tag);
            var notNode = new JsonObject();
            notNode.addProperty("type", "neoforge:not");
            notNode.add("value", tagEmpty);
            ands.add(notNode);
        }
        if (ands.size() == 1) {
            return ands.get(0);
        }
        var node = new JsonObject();
        node.addProperty("type", "neoforge:and");
        node.add("values", ands);
        return node;
    }

    private static JsonElement featuresEnabled(JsonObject condition) {
        var node = new JsonObject();
        node.addProperty("type", "neoforge:feature_flags_enabled");
        var features = condition.get("features");
        if (features != null) {
            node.add("features", features);
        }
        return node;
    }

    private static JsonElement always() {
        var node = new JsonObject();
        node.addProperty("type", "neoforge:always");
        return node;
    }

    private static JsonElement never() {
        var node = new JsonObject();
        node.addProperty("type", "neoforge:never");
        return node;
    }

    /** 把数组整体包成一条 and，用于和已有 neoforge 条件合并。 */
    private static JsonElement wrapAll(JsonArray array) {
        if (array.size() == 1) {
            return array.get(0);
        }
        var node = new JsonObject();
        node.addProperty("type", "neoforge:and");
        node.add("values", array);
        return node;
    }

    private static List<String> values(JsonObject condition) {
        var out = new ArrayList<String>();
        var values = condition.getAsJsonArray("values");
        if (values != null) {
            for (var value : values) {
                if (value.isJsonPrimitive()) {
                    out.add(value.getAsString());
                }
            }
        }
        return out;
    }

    private static String string(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }
}
