package dev.mcloader.compat.mixin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 开发期发现源：每个直接子目录若含 {@code fabric.mod.json}，就当成一个 Fabric mod。
 * 生产实现应改为遍历 FML 的 {@code LoadingModList} → {@code IModFile}。
 */
public final class DirectoryFabricModSource implements FabricModSource {

    public static final String PROPERTY = "mcloader.fabricMods.dir";

    @Override
    public List<FabricMod> discover() {
        var configured = System.getProperty(PROPERTY);
        if (configured == null || configured.isBlank()) {
            return List.of();
        }

        var root = Path.of(configured);
        if (!Files.isDirectory(root)) {
            return List.of();
        }

        var out = new ArrayList<FabricMod>();
        try (var dirs = Files.list(root)) {
            for (var dir : (Iterable<Path>) dirs::iterator) {
                if (!Files.isDirectory(dir) || !Files.isRegularFile(dir.resolve("fabric.mod.json"))) {
                    continue;
                }
                var files = new HashMap<String, byte[]>();
                try (var walk = Files.walk(dir)) {
                    for (var path : (Iterable<Path>) walk::iterator) {
                        if (Files.isRegularFile(path)) {
                            files.put(dir.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
                        }
                    }
                }
                var modId = parseId(files.get("fabric.mod.json"));
                out.add(new FabricMod(modId, files));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static String parseId(byte[] metadata) {
        if (metadata == null) {
            return "unknown";
        }
        var json = new String(metadata, StandardCharsets.UTF_8);
        var marker = "\"id\"";
        var at = json.indexOf(marker);
        if (at < 0) {
            return "unknown";
        }
        var colon = json.indexOf(':', at + marker.length());
        var quote = json.indexOf('"', colon + 1);
        var end = json.indexOf('"', quote + 1);
        return quote < 0 || end < 0 ? "unknown" : json.substring(quote + 1, end);
    }
}
