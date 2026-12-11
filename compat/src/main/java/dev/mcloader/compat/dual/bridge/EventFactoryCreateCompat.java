package dev.mcloader.compat.dual.bridge;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Function;

/**
 * 给旧版 Fabric API 的 {@code EventFactory} 补 {@code create(Class)} 用。
 *
 * <h2>为什么需要</h2>
 * ModMenu / Sodium / Iris 会把依赖打进自己的 jar（jarjar）。它们内嵌的是
 * {@code fabric-api-base-2.0.6}，而那个版本的 {@code EventFactory} 方法表只有：
 * <pre>
 *   createArrayBacked(Class, Function)
 *   createArrayBacked(Class, T, Function)
 *   createWithPhases(Class, Function, Identifier...)
 * </pre>
 * <b>没有 {@code create(Class)}，也没有 {@code invoker(...)}。</b>
 * 而主环境（Fabric API 0.169）的 {@code fabric-entity-events-v1} 里
 * {@code ServerPlayerEvents.<clinit>} 直接调 {@code EventFactory.create(Class)}，
 * 于是 {@code NoSuchMethodError}，整个 {@code fabric-data-attachment} 初始化器失败。
 *
 * <h2>怎么补</h2>
 * {@code create(Class)} 的语义是"按 INVOKE_ALL 行为创建一个 Event"——
 * 即**依次调用所有监听器，不关心返回值**。这在旧版可以用
 * {@code createArrayBacked(Class, Function<T[], T>)} 实现：
 * 传一个 invoker factory，它返回一个动态代理，代理方法被调用时遍历所有监听器。
 *
 * <p>为什么放在 app classloader 上：{@code ToolAgent} 注入的字节码来自
 * {@code fabric.api._26._3} 模块，而本类由 app loader 定义，
 * 两者都能看到同一份 {@code Class}，类型同一性成立（同 {@link dev.mcloader.compat.dual.bridge.TaggedChoiceExtension} 的做法）。
 *
 * @see <a href="https://github.com/FabricMC/fabric/blob/2.1.1/fabric-api-base/src/main/java/net/fabricmc/fabric/impl/base/event/EventFactoryImpl.java">EventFactoryImpl (2.1.1)</a>
 */
public final class EventFactoryCreateCompat {

    private EventFactoryCreateCompat() {}

    /**
     * 对应 {@code EventFactory.create(Class)}：INVOKE_ALL 语义。
     *
     * @param type 监听器接口（必须恰好有一个抽象方法）
     */
    public static <T> Object create(Class<T> type) {
        return createArrayBacked(type, invokeAllInvoker(type));
    }

    /**
     * 反射调当前**运行时**的 {@code EventFactory.createArrayBacked}。
     *
     * <p>类加载器选择很关键：本类由 app loader 加载（工具 jar 在 classpath 上），
     * 而 {@code EventFactory} 由 TRANSFORMER loader 定义（fabric.api._26._3 模块）。
     * 直接 {@code getClassLoader()} 拿到 app loader，会
     * {@code ClassNotFoundException}（实测踩过）。TCCL 在 modloading 阶段指向
     * TRANSFORMER loader，能同时看到 Fabric 类和本类（app loader 是它的父级）。
     */
    @SuppressWarnings("unchecked")
    private static <T> Object createArrayBacked(Class<T> type, Function<T[], T> invokerFactory) {
        var loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = EventFactoryCreateCompat.class.getClassLoader();
        }
        try {
            var factory = Class.forName("net.fabricmc.fabric.api.event.EventFactory", true, loader);
            var m = factory.getMethod("createArrayBacked", Class.class, Function.class);
            return m.invoke(null, type, invokerFactory);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Cannot call EventFactory.createArrayBacked via TCCL=" + loader, e);
        }
    }

    /**
     * 对应 {@code EventFactory.create(Class, Behavior)}。
     *
     * <p>{@code behavior} 是新版枚举，按 {@code name()} 区分：
     * <ul>
     *   <li>{@code INVOKE_ALL} → 依次调用，不合并返回值（返回 null）</li>
     *   <li>{@code FIRST_RESULT} → 遇到第一个非 null 返回值就返回它</li>
     *   <li>{@code FIRST_SUBSCRIBER} / {@code LAST_SUBSCRIBER} → 反向/正向取第一个监听器</li>
     *   <li>其它 → 退回 INVOKE_ALL 语义</li>
     * </ul>
     */
    public static <T> Object create(Class<T> type, Object behavior) {
        var name = behavior == null ? "INVOKE_ALL" : String.valueOf(readName(behavior));
        return switch (name) {
            case "FIRST_RESULT" -> createArrayBacked(type, firstResultInvoker(type));
            case "FIRST_SUBSCRIBER" -> createArrayBacked(type, firstListenerInvoker(type, false));
            case "LAST_SUBSCRIBER" -> createArrayBacked(type, firstListenerInvoker(type, true));
            default -> createArrayBacked(type, invokeAllInvoker(type));
        };
    }

    /**
     * 对应 {@code EventFactory.create(Class, Behavior, ExceptionHandling)}。
     * 异常处理策略在反射代理下差异很小（都会抛出），因此等同于两参版本。
     */
    public static <T> Object create(Class<T> type, Object behavior, Object exceptions) {
        return create(type, behavior);
    }

    /**
     * 对应 {@code EventFactory.invoker(Class, Behavior, ExceptionHandling)}。
     */
    public static <T> Function<T[], T> invoker(Class<T> type, Object behavior, Object exceptions) {
        var name = behavior == null ? "INVOKE_ALL" : String.valueOf(readName(behavior));
        return switch (name) {
            case "FIRST_RESULT" -> firstResultInvoker(type);
            case "FIRST_SUBSCRIBER" -> firstListenerInvoker(type, false);
            case "LAST_SUBSCRIBER" -> firstListenerInvoker(type, true);
            default -> invokeAllInvoker(type);
        };
    }

    /** 读枚举的 name()，拿不到就用 toString()。 */
    private static Object readName(Object enumLike) {
        try {
            var m = enumLike.getClass().getMethod("name");
            return m.invoke(enumLike);
        } catch (ReflectiveOperationException e) {
            return enumLike.toString();
        }
    }

    /** FIRST_RESULT：返回第一个非 null 结果。 */
    private static <T> Function<T[], T> firstResultInvoker(Class<T> type) {
        return listeners -> {
            // **不能返回 null**：调用方拿到 invoker 后会直接调用它
            // （例如 BuiltInBlockModelsCallback.EVENT.invoker().createBlockModels(...)），
            // 返回 null 立刻 NPE。空监听器时也要给一个什么都不做的代理。
            if (listeners == null) {
                listeners = emptyListenerArray(type);
            }
            @SuppressWarnings("unchecked")
            var proxy = (T) Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, new FirstResultHandler(listeners));
            return proxy;
        };
    }

    /** FIRST_SUBSCRIBER / LAST_SUBSCRIBER：只调第一个（或最后一个）监听器。 */
    private static <T> Function<T[], T> firstListenerInvoker(Class<T> type, boolean last) {
        return listeners -> {
            // **不能返回 null**：调用方拿到 invoker 后会直接调用它
            // （例如 BuiltInBlockModelsCallback.EVENT.invoker().createBlockModels(...)），
            // 返回 null 立刻 NPE。空监听器时也要给一个什么都不做的代理。
            if (listeners == null) {
                listeners = emptyListenerArray(type);
            }
            Object only = listeners.length == 0
                    ? null
                    : (last ? listeners[listeners.length - 1] : listeners[0]);
            @SuppressWarnings("unchecked")
            var proxy = (T) Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, new SingleHandler(only));
            return proxy;
        };
    }

    /** 返回第一个非 null 结果。 */
    private record FirstResultHandler(Object[] listeners) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(proxy, method, args);
            }
            for (var listener : listeners) {
                if (listener == null) {
                    continue;
                }
                Object result = method.invoke(listener, args);
                if (result != null) {
                    return result;
                }
            }
            return defaultValue(method.getReturnType());
        }
    }

    /** 只调一个监听器。 */
    private record SingleHandler(Object listener) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(proxy, method, args);
            }
            return listener == null ? defaultValue(method.getReturnType()) : method.invoke(listener, args);
        }
    }

    /**
     * 基本类型返回值不能返回 {@code null}，否则调用方自动拆箱立刻 NPE
     * （实测：某个监听器接口方法返回 boolean，代理返回 null → "Cannot invoke
     * Boolean.booleanValue() because the return value ... is null"）。
     */
    private static Object defaultValue(Class<?> returnType) {
        if (returnType == void.class) return null;
        if (returnType == boolean.class) return Boolean.FALSE;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == short.class) return (short) 0;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0f;
        if (returnType == double.class) return 0d;
        if (returnType == char.class) return (char) 0;
        return null;
    }

    /** 造一个类型正确的空监听器数组，避免 ClassCastException。 */
    @SuppressWarnings("unchecked")
    private static <T> T[] emptyListenerArray(Class<T> type) {
        return (T[]) java.lang.reflect.Array.newInstance(type, 0);
    }

    /** Object 的三个方法不能转发给监听器。 */
    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "equals" -> proxy == (args != null && args.length > 0 ? args[0] : null);
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> "EventInvoker(" + method.getDeclaringClass().getName() + ")";
            default -> null;
        };
    }

    /**
     * 对应 {@code EventFactory.invokerUntil(Class, Object, ExceptionHandling)}：
     * 依次调用监听器，遇到第一个返回值 {@code != passValue} 就停下并返回它；
     * 全部返回 {@code passValue}（或没有监听器）则返回 {@code passValue}。
     *
     * <p>这是 {@code ServerPlayerEvents} 一类"可拦截"事件用的语义
     * （{@code EventResult.PASS} 表示放行）。
     */
    public static <T> Function<T[], T> invokerUntil(Class<T> type, Object passValue, Object exceptions) {
        return listeners -> {
            // **不能返回 null**：调用方拿到 invoker 后会直接调用它
            // （例如 BuiltInBlockModelsCallback.EVENT.invoker().createBlockModels(...)），
            // 返回 null 立刻 NPE。空监听器时也要给一个什么都不做的代理。
            if (listeners == null) {
                listeners = emptyListenerArray(type);
            }
            var handler = new UntilHandler(listeners, passValue);
            @SuppressWarnings("unchecked")
            var proxy = (T) Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, handler);
            return proxy;
        };
    }

    /** 依次调用，遇到返回值 != passValue 就返回它。 */
    private record UntilHandler(Object[] listeners, Object passValue) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "EventInvokerUntil(" + method.getDeclaringClass().getName() + ")";
                    default -> null;
                };
            }
            for (var listener : listeners) {
                if (listener == null) {
                    continue;
                }
                Object result = method.invoke(listener, args);
                if (result != passValue) {
                    return result;
                }
            }
            return passValue;
        }
    }

    /**
     * 生成 INVOKE_ALL 的 invoker：返回一个实现 {@code type} 的动态代理，
     * 每次调用都按顺序把参数转发给所有监听器，并返回 {@code null}
     * （INVOKE_ALL 不合并返回值；监听器方法的返回类型通常是 void）。
     */
    private static <T> Function<T[], T> invokeAllInvoker(Class<T> type) {
        return listeners -> {
            // **不能返回 null**：调用方拿到 invoker 后会直接调用它
            // （例如 BuiltInBlockModelsCallback.EVENT.invoker().createBlockModels(...)），
            // 返回 null 立刻 NPE。空监听器时也要给一个什么都不做的代理。
            if (listeners == null) {
                listeners = emptyListenerArray(type);
            }
            var handler = new InvokeAllHandler(listeners);
            @SuppressWarnings("unchecked")
            var proxy = (T) Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, handler);
            return proxy;
        };
    }

    /** 依次调用所有监听器，返回 null。 */
    private record InvokeAllHandler(Object[] listeners) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            // Object 的方法不该被转发给监听器
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "EventInvoker(" + method.getDeclaringClass().getName() + ")";
                    default -> null;
                };
            }
            for (var listener : listeners) {
                if (listener != null) {
                    method.invoke(listener, args);
                }
            }
            return defaultValue(method.getReturnType());
        }
    }
}
