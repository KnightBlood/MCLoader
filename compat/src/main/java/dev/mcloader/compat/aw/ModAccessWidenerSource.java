package dev.mcloader.compat.aw;

import java.util.List;

/**
 * AW 文件的发现入口。
 *
 * <p>生产实现需要遍历 FML 的 {@code LoadingModList} → 每个 {@code IModFile} 读
 * {@code fabric.mod.json} 的 {@code "accessWidener"} 字段（单值）和 {@code "accessWidenerV2"}（可选），
 * 再用 {@code modFile.getContents().readFile(path)} 拿到内容。
 *
 * <p>之所以抽成接口而不是直接写死 FML 内部调用：这个模块要能脱离 NeoForge 依赖做单测，
 * 而 {@code IMercurialFile} / {@code LoadingModList} 属于 loader 内部包，版本间会变。
 */
public interface ModAccessWidenerSource {

    /** 通过 {@link java.util.ServiceLoader} 发现；实现类需自行去重。 */
    List<AccessWidenerFile> discover();
}
