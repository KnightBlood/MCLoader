package dev.mcloader.compat.mixin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 只解析共存需要的三个字段，语义照抄 fabric-loader 的 {@code V1ModMetadataParser}：
 *
 * <pre>
 * {
 *   "id": "example",
 *   "accessWidener": "example.accesswidener",
 *   "mixins": [
 *     "example.mixins.json",
 *     { "config": "example-client.mixins.json", "environment": "client" }
 *   ]
 * }
 * </pre>
 *
 * <p>字符串条目等同 {@code universal}；对象条目必须有 {@code config}，{@code environment} 可省略。
 */
public final class FabricModParser {

    private FabricModParser() {}

    public record MixinEntry(String config, Env environment) {}

    /** @param metadata fabric.mod.json 的文本内容 */
    public static FabricMetadata parse(String modId, String metadata) {
        JsonObject root;
        try {
            var element = JsonParser.parseString(metadata);
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("fabric.mod.json root must be an object");
            }
            root = element.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid fabric.mod.json of mod " + modId, e);
        }

        var mixins = new ArrayList<MixinEntry>();
        var array = root.getAsJsonArray("mixins");
        if (array != null) {
            for (var element : array) {
                mixins.add(parseEntry(modId, element));
            }
        }

        var parsedId = string(root, "id");
        if (parsedId == null || parsedId.isBlank()) {
            parsedId = modId;
        }
        return new FabricMetadata(
                parsedId,
                Env.parse(string(root, "environment")),
                string(root, "accessWidener"),
                string(root, "classTweaker"),
                List.copyOf(mixins));
    }

    public static FabricMetadata parse(FabricMod mod) {
        var bytes = mod.file("fabric.mod.json");
        if (bytes == null) {
            throw new IllegalArgumentException("Mod " + mod.id() + " has no fabric.mod.json");
        }
        return parse(mod.id(), new String(bytes, StandardCharsets.UTF_8));
    }

    private static MixinEntry parseEntry(String modId, JsonElement element) {
        if (element.isJsonPrimitive()) {
            return new MixinEntry(element.getAsString(), Env.UNIVERSAL);
        }
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException("Invalid mixin entry in mod " + modId);
        }

        JsonObject object = element.getAsJsonObject();
        var config = string(object, "config");
        if (config == null || config.isBlank()) {
            throw new IllegalArgumentException("Missing 'config' in mixin entry of mod " + modId);
        }
        var environmentNode = object.get("environment");
        var environment = environmentNode == null || environmentNode.isJsonNull()
                ? Env.UNIVERSAL
                : Env.parse(environmentNode.getAsString());
        return new MixinEntry(config, environment);
    }

    private static String string(JsonObject object, String key) {
        var element = object.get(key);
        return element == null || element.isJsonNull() ? null : element.getAsString();
    }
}
