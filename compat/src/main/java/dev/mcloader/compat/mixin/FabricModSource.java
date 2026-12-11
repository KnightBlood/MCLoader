package dev.mcloader.compat.mixin;

import java.util.List;

/**
 * Fabric mod 的发现入口。与 {@code dev.mcloader.compat.aw.ModAccessWidenerSource} 一样，
 * 生产实现遍历 FML 的 {@code LoadingModList} → {@code IModFile}，把每个 mod 的
 * {@code fabric.mod.json} 及其引用的 mixin 配置 / AW 文件读进 {@link FabricMod}。
 */
public interface FabricModSource {

    List<FabricMod> discover();
}
