package dev.mcloader.compat.aw;

import java.util.List;

/**
 * 一个已解析的 {@code .accesswidener} 文件。
 *
 * @param source    来源描述（mod id 或文件路径），仅用于报错与审计
 * @param version   1 或 2
 * @param namespace 文件头声明的命名空间（{@code official} / {@code named} / {@code intermediary}）
 */
public record AccessWidenerFile(String source, int version, String namespace, List<AccessWidenerEntry> entries) {

    public AccessWidenerFile {
        entries = List.copyOf(entries);
    }

    /**
     * 26.3 起官方 jar 已去混淆，Fabric 的运行时命名空间默认也是 {@code official}，
     * 所以 {@code official} / {@code named} 都能直接套用。
     * {@code intermediary} 说明这个 mod 是 1.21.x 及更早编译的，目标名对不上，
     * 必须由上层拒绝加载，而不是在这里静默忽略（静默忽略会变成运行期 NoSuchFieldError）。
     */
    public boolean isNamespaceCompatible() {
        return "official".equals(namespace) || "named".equals(namespace);
    }
}
