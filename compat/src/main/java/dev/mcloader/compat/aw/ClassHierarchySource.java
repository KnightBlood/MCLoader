package dev.mcloader.compat.aw;

/**
 * 类层次查询。刻意不直接用 NeoForge 的 {@code BytecodeProvider}，这样引擎可以脱离 SPI 单测。
 *
 * <p>生产实现在 {@code FabricAccessWidenerProcessor#link} 里把
 * {@code LinkContext.bytecodeProvider()} 适配成这个接口。
 */
@FunctionalInterface
public interface ClassHierarchySource {

    /** @param internalName {@code a/b/C} 形式 */
    byte[] bytecode(String internalName) throws ClassNotFoundException;

    /** 没有字节码来源时用这个；所有查询都会抛 {@link ClassNotFoundException}，transitive 条目因此全部失效。 */
    ClassHierarchySource EMPTY = name -> {
        throw new ClassNotFoundException(name);
    };
}
