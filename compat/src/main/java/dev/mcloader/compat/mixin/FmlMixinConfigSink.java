package dev.mcloader.compat.mixin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.service.MixinService;

/**
 * 把配置注册到 NeoForge 的 {@code FMLMixinService}。
 *
 * <p>只有 {@code addMixinConfigContent} 用反射：它在 FML 的 loader 内部包里，
 * 直接引用会把本模块绑死在 fancymodloader 的编译产物上，而这里只想验证可编译的中间层。
 * Mixin 自己的 API（{@code Mixins} / {@code FabricUtil} / {@code Config}）都是公开稳定接口，直接调用。
 *
 * <p>顺序不能反：先塞内容，再 {@code addConfiguration}。
 * {@code FMLMixinService.getResourceAsStream} 会优先命中内容映射，
 * 因此绕开了 Mixin 通过 TCL 找资源的路径（这条路径在 {@code MixinFacade.finishInitialization}
 * 之前是坏的）。
 */
public final class FmlMixinConfigSink implements MixinConfigSink {

    private static final String ADD_CONTENT = "addMixinConfigContent";

    @Override
    public void register(String configName, byte[] content, String modId) {
        var service = MixinService.getService();
        if (service == null) {
            throw new IllegalStateException("Mixin service is not initialized; cannot register " + configName);
        }

        var addContent = findAddContent(service);
        try {
            addContent.invoke(service, configName, content);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException("Failed to supply mixin config content for " + configName, e);
        }

        Mixins.addConfiguration(configName);

        // 与 MixinFacade.addMixins() 对 NeoForge mod 做的事保持一致：
        // 打上来源 mod 与保守的行为版本，避免 mixin 按 0.17.5 的新语义解释旧 mod 的注入器。
        for (var config : Mixins.getConfigs()) {
            if (configName.equals(config.getName())) {
                config.getConfig().decorate(FabricUtil.KEY_MOD_ID, modId);
                config.getConfig().decorate(FabricUtil.KEY_COMPATIBILITY, FabricUtil.COMPATIBILITY_0_17_1);
                break;
            }
        }
    }

    private static Method findAddContent(Object service) {
        try {
            var method = service.getClass().getMethod(ADD_CONTENT, String.class, byte[].class);
            if (!method.canAccess(service)) {
                method.setAccessible(true);
            }
            return method;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "Mixin service " + service.getClass().getName()
                            + " has no " + ADD_CONTENT + "(String, byte[]); expected NeoForge's FMLMixinService",
                    e);
        }
    }
}
