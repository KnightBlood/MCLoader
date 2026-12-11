package dev.mcloader.compat.dual.bridge;

/**
 * Fabric {@code net.fabricmc.fabric.impl.dimension.TaggedChoiceExtension} 的桥接口。
 *
 * <p>为什么存在：见 {@code dev.mcloader.compat.dual.DfuTaggedChoiceBridge}。
 * DFU 的 {@code TaggedChoice} 由 app loader 加载，Mixin（TRANSFORMER 侧）无法织入；
 * 而 Fabric 原接口类在 {@code net.fabricmc.fabric.impl.dimension} 包里，
 * 该包被 fabric 模块占用，ModuleClassLoader 的 packageLookup 委托决定了
 * TRANSFORMER 侧永远自己加载它 —— app loader 上的 DFU 类不可能实现同一个 Class。
 *
 * <p>本接口放在没有任何模块占用的 {@code dev.mcloader.compat.dual.bridge} 包里，
 * 由工具 jar（app classpath）提供；TRANSFORMER 的类按包名委托也会落到
 * fallback（app）加载器上，于是 Fabric 代码、DFU 类、桥接口三者拿到的是
 * <b>同一个 Class</b>。工具在读取 Fabric mixin/impl 类时把原接口引用改写到
 * 这里（MixinClassNodeBridge.rewriteInterfaceReferences），在 DFU 类上则由
 * DfuTaggedChoiceBridge 直接织入本接口。
 *
 * <p>方法签名必须与 Fabric 原接口逐字一致。
 */
public interface TaggedChoiceExtension {
    void fabric$setFailSoft(boolean failSoft);
}
