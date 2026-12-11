package dev.mcloader.compat.dual.bridge;

/**
 * Fabric {@code net.fabricmc.fabric.impl.dimension.TaggedChoiceTypeExtension} 的桥接口。
 * 背景与原理同 {@link TaggedChoiceExtension}。方法签名与 Fabric 原接口逐字一致。
 */
public interface TaggedChoiceTypeExtension {
    void fabric$setFailSoft(boolean failSoft);
}
