package dev.mcloader.compat.ffapi.hud;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcloader.compat.ToolAgent;

/**
 * 把 Fabric HudElementRegistry 的注册桥到 NeoForge 原生 GuiLayer 体系。
 *
 * <p>对齐 FFAPI 的 HudElementRegistryImpl：Fabric 原 HudMixin 依赖的 15 个
 * Hud.extract* 调用点在 NeoForge 26.3 全部改成 method ref，无法运行时重映射。
 * HudMixin 因此禁用；这里保留 Fabric 公开 API 的注册入口，但把每个 layer
 * 注册成 NeoForge RegisterGuiLayersEvent 的 GuiLayer。
 *
 * <p>全部用反射：工具 jar 在 app classloader 上，Fabric 与 NeoForge 类都可能只在
 * 游戏层可见。方法签名用 Object，由 ToolAgent 改写调用点。
 */
public final class FabricHudBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Compat");

    private static final Map<String, String> FABRIC_TO_NEO = buildVanillaIdMap();
    private static final List<Consumer<Object>> LATE_CALLS = new ArrayList<>();
    private static ClassLoader gameLoader;
    private static Class<?> guiLayerClass;
    private static boolean registered;

    private FabricHudBridge() {}

    /** 由 ToolAgent 在 GuiLayerManager.initModdedLayers 的 HEAD 调用。 */
    public static void install(Object manager) {
        try {
            gameLoader = manager.getClass().getClassLoader();
            ToolAgent.ensureModuleOpen(manager.getClass());

            Field layersField = findField(manager.getClass(), "layers");
            layersField.setAccessible(true);
            Object layers = layersField.get(manager);

            Class<?> eventClass = Class.forName(
                    "net.neoforged.neoforge.client.event.RegisterGuiLayersEvent", true, gameLoader);
            Object event = eventClass.getConstructor(List.class).newInstance(layers);
            register(event);
        } catch (Throwable t) {
            LOGGER.error("Fabric HUD bridge failed to install", t);
        }
    }

    public static void register(Object event) {
        LATE_CALLS.forEach(call -> call.accept(event));
        LATE_CALLS.clear();
        registered = true;
    }

    public static void addFirst(Object id, Object element) {
        enqueue(event -> invokeEvent(event, "registerBelowAll", id, asGuiLayer(element)));
    }

    public static void addLast(Object id, Object element) {
        enqueue(event -> invokeEvent(event, "registerAboveAll", id, asGuiLayer(element)));
    }

    public static void attachElementBefore(Object beforeThis, Object id, Object element) {
        enqueue(event -> invokeEvent(event, "registerBelow",
                translate(beforeThis), translate(id), asGuiLayer(element)));
    }

    public static void attachElementAfter(Object afterThis, Object id, Object element) {
        enqueue(event -> invokeEvent(event, "registerAbove",
                translate(afterThis), translate(id), asGuiLayer(element)));
    }

    public static void removeElement(Object id) {
        UnaryOperator<Object> noop = layer -> asNoopLayer();
        enqueue(event -> invokeEvent(event, "wrapLayer", translate(id), noop));
    }

    @SuppressWarnings("unchecked")
    public static void replaceElement(Object id, Object replacer) {
        Function<Object, Object> function = (Function<Object, Object>) replacer;
        enqueue(event -> {
            UnaryOperator<Object> op = layer -> asGuiLayer(function.apply(asHudElement(layer)));
            invokeEvent(event, "wrapLayer", translate(id), op);
        });
    }

    private static void enqueue(Consumer<Object> call) {
        if (registered) {
            call.accept(currentEvent());
            return;
        }
        LATE_CALLS.add(call);
    }

    private static Object currentEvent() {
        try {
            Class<?> minecraftClass = Class.forName("net.minecraft.client.Minecraft", true, gameLoader);
            Object minecraft = minecraftClass.getMethod("getInstance").invoke(null);
            Field guiField = findField(minecraftClass, "gui");
            guiField.setAccessible(true);
            Object gui = guiField.get(minecraft);
            Field managerField = findField(gui.getClass(), "layerManager");
            managerField.setAccessible(true);
            Object manager = managerField.get(gui);

            Field layersField = findField(manager.getClass(), "layers");
            layersField.setAccessible(true);
            Class<?> eventClass = Class.forName(
                    "net.neoforged.neoforge.client.event.RegisterGuiLayersEvent", true, gameLoader);
            return eventClass.getConstructor(List.class).newInstance(layersField.get(manager));
        } catch (Throwable t) {
            LOGGER.error("Fabric HUD bridge could not obtain current layer manager", t);
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        throw new NoSuchFieldException(name + " on " + type.getName());
    }

    private static void invokeEvent(Object event, String name, Object... args) {
        if (event == null) {
            return;
        }
        try {
            Method method = Arrays.stream(event.getClass().getMethods())
                    .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length)
                    .findFirst()
                    .orElseThrow(() -> new NoSuchMethodException(name));
            method.invoke(event, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("NeoForge HUD event call failed: " + name, e);
        }
    }

    private static Object guiLayerClass() throws ClassNotFoundException {
        if (guiLayerClass == null) {
            guiLayerClass = Class.forName(
                    "net.neoforged.neoforge.client.gui.GuiLayer", true, gameLoader);
        }
        return guiLayerClass;
    }

    private static Object asGuiLayer(Object fabricElement) {
        try {
            Class<?> iface = (Class<?>) guiLayerClass();
            InvocationHandler handler = (proxy, method, args) -> {
                if ("render".equals(method.getName()) && args != null && args.length == 2) {
                    Method extract = findTwoArgMethod(fabricElement.getClass(), "extractRenderState");
                    extract.setAccessible(true);
                    extract.invoke(fabricElement, args[0], args[1]);
                    return null;
                }
                return objectMethod(proxy, method, args);
            };
            return Proxy.newProxyInstance(gameLoader, new Class<?>[] { iface }, handler);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("NeoForge GuiLayer is unavailable", e);
        }
    }

    private static Object asNoopLayer() {
        try {
            Class<?> iface = (Class<?>) guiLayerClass();
            InvocationHandler handler = (proxy, method, args) -> objectMethod(proxy, method, args);
            return Proxy.newProxyInstance(gameLoader, new Class<?>[] { iface }, handler);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("NeoForge GuiLayer is unavailable", e);
        }
    }

    private static Object asHudElement(Object neoLayer) {
        try {
            Class<?> iface = Class.forName(
                    "net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement", true, gameLoader);
            InvocationHandler handler = (proxy, method, args) -> {
                if ("extractRenderState".equals(method.getName()) && args != null && args.length == 2) {
                    Method render = findTwoArgMethod(neoLayer.getClass(), "render");
                    render.setAccessible(true);
                    render.invoke(neoLayer, args[0], args[1]);
                    return null;
                }
                return objectMethod(proxy, method, args);
            };
            return Proxy.newProxyInstance(gameLoader, new Class<?>[] { iface }, handler);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Fabric HudElement is unavailable", e);
        }
    }

    private static Method findTwoArgMethod(Class<?> type, String name) {
        return Arrays.stream(type.getMethods())
                .filter(m -> m.getName().equals(name) && m.getParameterCount() == 2)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(name + "(2 args) not found on " + type.getName()));
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "toString" -> {
                return "FabricHudBridge$Layer";
            }
            case "hashCode" -> {
                return System.identityHashCode(proxy);
            }
            case "equals" -> {
                return proxy == (args == null ? null : args[0]);
            }
            default -> {
                return null;
            }
        }
    }

    private static Object translate(Object id) {
        if (id == null) {
            return null;
        }
        String neo = FABRIC_TO_NEO.get(id.toString());
        if (neo == null) {
            return id;
        }
        try {
            Method tryParse = id.getClass().getMethod("tryParse", String.class);
            return tryParse.invoke(null, neo);
        } catch (ReflectiveOperationException e) {
            LOGGER.error("Fabric HUD bridge could not parse {}", neo, e);
            return id;
        }
    }

    private static Map<String, String> buildVanillaIdMap() {
        Map<String, String> map = new HashMap<>();
        map.put("minecraft:misc_overlays", "minecraft:camera_overlays");
        map.put("minecraft:crosshair", "minecraft:crosshair");
        map.put("minecraft:spectator_menu", "minecraft:hotbar");
        map.put("minecraft:hotbar", "minecraft:hotbar");
        map.put("minecraft:armor_bar", "minecraft:armor_level");
        map.put("minecraft:health_bar", "minecraft:player_health");
        map.put("minecraft:food_bar", "minecraft:food_level");
        map.put("minecraft:air_bar", "minecraft:air_level");
        map.put("minecraft:mount_health", "minecraft:vehicle_health");
        map.put("minecraft:info_bar", "minecraft:contextual_info_bar_background");
        map.put("minecraft:info_bar_foreground", "minecraft:contextual_info_bar");
        map.put("minecraft:experience_level", "minecraft:experience_level");
        map.put("minecraft:held_item_tooltip", "minecraft:selected_item_name");
        map.put("minecraft:spectator_tooltip", "minecraft:spectator_tooltip");
        map.put("minecraft:mob_effects", "minecraft:effects");
        map.put("minecraft:boss_bar", "minecraft:boss_overlay");
        map.put("minecraft:sleep", "minecraft:sleep_overlay");
        map.put("minecraft:demo_timer", "minecraft:demo_overlay");
        map.put("minecraft:scoreboard", "minecraft:scoreboard_sidebar");
        map.put("minecraft:overlay_message", "minecraft:overlay_message");
        map.put("minecraft:title_and_subtitle", "minecraft:title");
        map.put("minecraft:chat", "minecraft:chat");
        map.put("minecraft:player_list", "minecraft:tab_list");
        map.put("minecraft:subtitles", "minecraft:subtitle_overlay");
        return map;
    }
}
