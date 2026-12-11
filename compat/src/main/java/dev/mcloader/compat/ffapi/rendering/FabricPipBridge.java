package dev.mcloader.compat.ffapi.rendering;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcloader.compat.ToolAgent;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.RegisterPictureInPictureRenderersEvent;

/**
 * 把 Fabric 的 PictureInPictureRendererRegistry 工厂桥到 NeoForge 原生 PiP 事件。
 *
 * <p>对齐 FFAPI 的 {@code PictureInPictureRendererRegistryImpl.apply(event)}：
 * 原 Fabric GuiRendererMixin 会把 Fabric {@code PictureInPictureRenderer} 直接塞进
 * NeoForge 的 {@code pictureInPictureRendererPools}（值类型是
 * {@code PictureInPictureRendererPool}），渲染时必然 ClassCastException。
 * 这里在 NeoForge 构造事件后、postEvent 前，把每个 Fabric factory 注册成
 * NeoForge 的 renderer supplier，由 NeoForge 自己创建池。
 */
public final class FabricPipBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private FabricPipBridge() {}

    public static void apply(RegisterPictureInPictureRenderersEvent event) {
        try {
            ClassLoader loader = event.getClass().getClassLoader();
            Class<?> registry = Class.forName(
                    "net.fabricmc.fabric.impl.client.rendering.PictureInPictureRendererRegistryImpl",
                    true, loader);
            Class<?> contextInterface = Class.forName(
                    "net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry$Context",
                    true, loader);
            Class<?> contextImpl = Class.forName(
                    "net.fabricmc.fabric.impl.client.rendering.PictureInPictureRendererRegistryImpl$ContextImpl",
                    true, loader);

            ToolAgent.ensureModuleOpen(registry, contextImpl, contextInterface);

            Field factoriesField = registry.getDeclaredField("FACTORIES");
            factoriesField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> factories = (List<Object>) factoriesField.get(null);

            Field frozenField = registry.getDeclaredField("frozen");
            frozenField.setAccessible(true);
            frozenField.setBoolean(null, true);

            Constructor<?> contextCtor = contextImpl.getDeclaredConstructor(Minecraft.class);
            contextCtor.setAccessible(true);
            Object context = contextCtor.newInstance(Minecraft.getInstance());

            Method createRenderer = contextInterface.getMethod("createRenderer");
            Method getRenderStateClass = null;
            Method register = event.getClass().getMethod("register", Class.class, Supplier.class);

            for (Object factory : factories) {
                Object renderer = createRenderer.invoke(factory, context);
                if (getRenderStateClass == null) {
                    getRenderStateClass = renderer.getClass().getMethod("getRenderStateClass");
                }
                Class<?> stateClass = (Class<?>) getRenderStateClass.invoke(renderer);
                Supplier<Object> supplier = () -> {
                    try {
                        return createRenderer.invoke(factory, context);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Fabric PiP factory failed", e);
                    }
                };
                register.invoke(event, stateClass, supplier);
                LOGGER.info("Fabric PiP bridge: registered {}", stateClass.getName());
            }
        } catch (Throwable t) {
            LOGGER.error("Fabric PiP bridge failed", t);
        }
    }
}
