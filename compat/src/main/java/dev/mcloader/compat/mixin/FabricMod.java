package dev.mcloader.compat.mixin;

import java.util.HashMap;
import java.util.Map;

/**
 * 一个 Fabric mod 的只读视图。刻意不依赖 FML 的 {@code IModFile}：
 * 生产实现负责从 {@code LoadingModList} 取，测试实现从目录取。
 *
 * @param id     fabric.mod.json 里的 mod id
 * @param files  mod 内路径（正斜杠、相对 mod 根）到内容的映射
 */
public record FabricMod(String id, Map<String, byte[]> files) {

    public FabricMod {
        files = Map.copyOf(files);
    }

    public byte[] file(String path) {
        return files.get(path);
    }

    public boolean hasFile(String path) {
        return files.containsKey(path);
    }

    public static Builder builder(String id) {
        return new Builder(id);
    }

    public static final class Builder {
        private final String id;
        private final Map<String, byte[]> files = new HashMap<>();

        private Builder(String id) {
            this.id = id;
        }

        public Builder put(String path, byte[] content) {
            files.put(path.replace('\\', '/'), content);
            return this;
        }

        public FabricMod build() {
            return new FabricMod(id, files);
        }
    }
}
