package dev.mcloader.compat.mixin;

/**
 * Mixin 配置注册出口。刻意做成接口：核心桥接逻辑可以脱离 Mixin/FML 单测。
 */
public interface MixinConfigSink {

    /**
     * @param configName 配置文件名（例如 {@code example.mixins.json}）
     * @param content    配置文件内容
     * @param modId      声明它的 mod，用于 Mixin 的 {@code FabricUtil.KEY_MOD_ID} 装饰
     */
    void register(String configName, byte[] content, String modId);
}
