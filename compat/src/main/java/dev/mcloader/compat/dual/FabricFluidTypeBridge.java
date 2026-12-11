package dev.mcloader.compat.dual;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 给"没有覆盖 {@code getFluidType()} 的 Fabric 流体"按需造一个 {@code FluidType}。
 *
 * <p>对齐 FFAPI 的 {@code internal/ffapi-fluid-types}：
 * {@code CommonHooksMixin} 在 {@code CommonHooks.getVanillaFluidType} 的
 * {@code new RuntimeException("Mod fluids must override getFluidType.")} 处拦截，
 * 换成 {@code FabricFluidTypes.getFluidType(fluid)}。
 *
 * <p>为什么必须拦：NeoForge 的 {@code Fluid.getFluidType()} 只认
 * {@code EMPTY / WATER / LAVA / MILK}，其余一律抛
 * {@code RuntimeException: Mod fluids must override getFluidType.}。
 * Fabric 的流体基类没有 {@code FluidType} 这个概念，所以 TechReborn 的 76 个流体
 * 一进世界（{@code LiquidBlock.neighborChanged} → {@code FluidInteractionRegistry.canInteract}
 * → {@code IFluidStateExtension.getFluidType}）就崩。
 *
 * <p>实现要点：
 * <ul>
 *   <li>本类由 <b>system classloader</b> 定义（agent jar 在启动 classpath 上），
 *       看不到 {@code net.neoforged.*} / {@code net.minecraft.*}，
 *       所以全程反射，且所有 {@code Class.forName} 都通过<b>实参自己的 loader</b> 解析。</li>
 *   <li>属性优先取 Fabric 的 {@code FluidVariantAttributes.getHandlerOrDefault(fluid)}；
 *       拿不到就用 FFAPI 同款默认值（不可推动实体、不可游泳、不会溺水）。</li>
 *   <li>按流体缓存，同一个流体永远拿到同一个 {@code FluidType} 实例。</li>
 *   <li>不往 {@code NeoForgeRegistries.FLUID_TYPES} 注册：{@code FluidType} 本身没有
 *       {@code getId()}，注册只是为了按 id 反查；本桥接的调用点（实体流体交互、
 *       方块邻居更新）都只按 {@code Fluid} 查，因此不必去解冻已冻结的注册表。</li>
 * </ul>
 */
public final class FabricFluidTypeBridge {

    private static final Map<Object, Object> CACHE = new ConcurrentHashMap<>();

    private static volatile boolean tried;
    private static volatile boolean ready;

    private static Method getHandlerOrDefault;
    private static Method variantOf;
    private static Method hLightEmission;
    private static Method hTemperature;
    private static Method hViscosity;
    private static Method hLighterThanAir;

    private static Method propsCreate;
    private static Method propsDescriptionId;
    private static Method propsLightLevel;
    private static Method propsDensity;
    private static Method propsTemperature;
    private static Method propsViscosity;
    private static Method propsCanPushEntity;
    private static Method propsCanSwim;
    private static Method propsCanDrown;
    private static Method propsPathType;
    private static Method propsAdjacentPathType;

    private static Constructor<?> fluidTypeCtor;
    private static Object fluidRegistry;
    private static Method registryGetKey;

    private FabricFluidTypeBridge() {
    }

    /**
     * 入口：{@code CommonHooks.getVanillaFluidType} 的抛异常分支被替换成
     * {@code return FabricFluidTypeBridge.getOrCreate(fluid);}。
     *
     * @param fluid {@code net.minecraft.world.level.material.Fluid} 实例
     * @return 该流体对应的 {@code FluidType}（永不返回 null，除非入参为 null）
     */
    public static Object getOrCreate(Object fluid) {
        if (fluid == null) {
            return null;
        }
        Object cached = CACHE.get(fluid);
        if (cached != null) {
            return cached;
        }
        Object created = create(fluid);
        Object prev = CACHE.putIfAbsent(fluid, created);
        return prev != null ? prev : created;
    }

    private static Object create(Object fluid) {
        init(fluid.getClass().getClassLoader());
        Object props;
        try {
            props = propsCreate.invoke(null);
            propsDescriptionId.invoke(props, descriptionId(fluid));
            // FFAPI 同款默认：Fabric 流体没有 NeoForge 的推进 / 游泳 / 溺水语义
            propsCanPushEntity.invoke(props, Boolean.FALSE);
            propsCanSwim.invoke(props, Boolean.FALSE);
            propsCanDrown.invoke(props, Boolean.FALSE);
            propsPathType.invoke(props, (Object) null);
            propsAdjacentPathType.invoke(props, (Object) null);

            Object variant = variantOf.invoke(null, fluid);
            Object handler = getHandlerOrDefault.invoke(null, fluid);
            if (handler != null && variant != null) {
                propsLightLevel.invoke(props, hLightEmission.invoke(handler, variant));
                propsTemperature.invoke(props, hTemperature.invoke(handler, variant));
                propsViscosity.invoke(props, hViscosity.invoke(handler, variant, null));
                boolean lighterThanAir = (Boolean) hLighterThanAir.invoke(handler, variant);
                propsDensity.invoke(props, lighterThanAir ? 0 : 1000);
            }
        } catch (Throwable t) {
            // 属性拼装失败不该致命：退回纯默认 Properties
            props = fallbackProperties();
        }
        try {
            return fluidTypeCtor.newInstance(props);
        } catch (Throwable t) {
            throw new IllegalStateException("MCLoader: cannot build FluidType for " + fluid, t);
        }
    }

    private static Object fallbackProperties() {
        try {
            Object props = propsCreate.invoke(null);
            propsCanPushEntity.invoke(props, Boolean.FALSE);
            propsCanSwim.invoke(props, Boolean.FALSE);
            propsCanDrown.invoke(props, Boolean.FALSE);
            propsPathType.invoke(props, (Object) null);
            propsAdjacentPathType.invoke(props, (Object) null);
            return props;
        } catch (Throwable t) {
            throw new IllegalStateException("MCLoader: cannot create FluidType.Properties", t);
        }
    }

    /** {@code block.<namespace>.<path>}，与 {@code Util.makeDescriptionId("block", key)} 等价。 */
    private static String descriptionId(Object fluid) {
        try {
            Object key = registryGetKey.invoke(fluidRegistry, fluid);
            if (key == null) {
                return "block.mcloader.unknown_fluid";
            }
            String s = key.toString(); // e.g. "techreborn:beryllium"
            int i = s.indexOf(':');
            return i < 0 ? "block." + s : "block." + s.substring(0, i) + "." + s.substring(i + 1);
        } catch (Throwable t) {
            return "block.mcloader.unknown_fluid";
        }
    }

    private static synchronized void init(ClassLoader loader) {
        if (tried) {
            if (!ready) {
                throw new IllegalStateException("MCLoader: fluid type bridge unavailable");
            }
            return;
        }
        tried = true;
        try {
            Class<?> fluidClass = Class.forName("net.minecraft.world.level.material.Fluid", false, loader);
            Class<?> attrs = Class.forName(
                    "net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariantAttributes", false, loader);
            Class<?> variant = Class.forName(
                    "net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant", false, loader);
            Class<?> handler = Class.forName(
                    "net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariantAttributeHandler", false, loader);
            Class<?> propsClass = Class.forName(
                    "net.neoforged.neoforge.fluids.FluidType$Properties", false, loader);
            Class<?> fluidType = Class.forName(
                    "net.neoforged.neoforge.fluids.FluidType", false, loader);
            Class<?> builtInRegistries = Class.forName(
                    "net.minecraft.core.registries.BuiltInRegistries", false, loader);

            getHandlerOrDefault = attrs.getMethod("getHandlerOrDefault", fluidClass);
            variantOf = variant.getMethod("of", fluidClass);

            hLightEmission = methodByName(handler, "getLightEmission", 1);
            hTemperature = methodByName(handler, "getTemperature", 1);
            // 不同版本第二参是 Block / Level，按"名字 + 2 参"找
            hViscosity = methodByName(handler, "getViscosity", 2);
            hLighterThanAir = methodByName(handler, "isLighterThanAir", 1);

            propsCreate = propsClass.getMethod("create");
            propsDescriptionId = propsClass.getMethod("descriptionId", String.class);
            propsLightLevel = propsClass.getMethod("lightLevel", int.class);
            propsDensity = propsClass.getMethod("density", int.class);
            propsTemperature = propsClass.getMethod("temperature", int.class);
            propsViscosity = propsClass.getMethod("viscosity", int.class);
            propsCanPushEntity = propsClass.getMethod("canPushEntity", boolean.class);
            propsCanSwim = propsClass.getMethod("canSwim", boolean.class);
            propsCanDrown = propsClass.getMethod("canDrown", boolean.class);
            propsPathType = methodByName(propsClass, "pathType", 1);
            propsAdjacentPathType = methodByName(propsClass, "adjacentPathType", 1);

            fluidTypeCtor = fluidType.getConstructor(propsClass);

            fluidRegistry = builtInRegistries.getField("FLUID").get(null);
            registryGetKey = methodByName(fluidRegistry.getClass(), "getKey", 1);

            ready = true;
        } catch (Throwable t) {
            ready = false;
            System.err.println("[MCLoader/Compat] fluid type bridge init failed: " + t);
        }
        if (!ready) {
            throw new IllegalStateException("MCLoader: fluid type bridge unavailable");
        }
    }

    /**
     * 按"名字 + 形参个数"找方法。NeoForge / Fabric 在不同小版本里
     * 第二参类型会从 {@code Block} 换成 {@code Level}，硬编码类型太脆。
     */
    private static Method methodByName(Class<?> owner, String name, int arity) {
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                return m;
            }
        }
        for (Method m : owner.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new IllegalStateException("MCLoader: no method " + owner.getName() + "#" + name + "/" + arity);
    }
}
