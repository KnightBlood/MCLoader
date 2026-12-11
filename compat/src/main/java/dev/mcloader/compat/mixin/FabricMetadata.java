package dev.mcloader.compat.mixin;

import java.util.List;

/**
 * 从 fabric.mod.json 解析出的共存相关信息。
 *
 * @param environment   fabric.mod.json 的 environment，决定这个 mod 是否参与当前侧
 * @param accessWidener 1.21.x 风格的 AW 文件路径，可能为 null
 * @param classTweaker  26.3 风格的 classTweaker 文件路径，可能为 null
 */
public record FabricMetadata(
        String modId,
        Env environment,
        String accessWidener,
        String classTweaker,
        List<FabricModParser.MixinEntry> mixins) {

    public FabricMetadata {
        mixins = List.copyOf(mixins);
    }
}
