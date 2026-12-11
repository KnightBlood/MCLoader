package dev.mcloader.compat.dual;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 诊断用：检查 {@code Pack} 实例上 {@code parentsPredicate} 的实际取值。
 *
 * <p>Mixin 的字段初始化合并依赖 {@code Constructor.findInitialiserInjectionPoint}：
 * 它优先找"与 mixin 字段同 key 的最后一个 PUTFIELD"，找不到才回退到最后一个
 * {@code INVOKESPECIAL <init>}。当目标构造器里没有任何同 key 的 PUTFIELD 时，
 * 注入点会落在构造器**开头**（super 之后），这对"代理构造器"本身是安全的。
 *
 * <p>但 26.3 的 {@code Pack} 有 public/private 两个构造器，且 public 用 {@code this(...)}
 * 委托、private 末尾才写 6 个字段。若某个子类或工厂走了不同路径，就可能出现某实例
 * 未经过注入点。这个探针用来实际取证，而不是靠读字节码猜。
 */
public final class PackFieldProbe {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");
    private static final String PROPERTY = "mcloader.probePack";

    private static final Map<Object, Boolean> SEEN = new IdentityHashMap<>();

    private PackFieldProbe() {}

    public static void inspect(Iterable<?> packs) {
        if (!Boolean.getBoolean(PROPERTY) || packs == null) {
            return;
        }
        var nullCount = 0;
        var total = 0;
        for (var pack : packs) {
            if (pack == null) {
                continue;
            }
            total++;
            synchronized (SEEN) {
                if (SEEN.containsKey(pack)) {
                    continue;
                }
                SEEN.put(pack, Boolean.TRUE);
            }
            var value = readParentsPredicate(pack);
            if (value == null) {
                nullCount++;
                LOGGER.warn("Pack instance with null parentsPredicate: class={}, id={}",
                        pack.getClass().getName(), describe(pack));
            }
        }
        LOGGER.info("Pack probe: {} instance(s), {} with null parentsPredicate", total, nullCount);
    }

    private static Object readParentsPredicate(Object pack) {
        Class<?> type = pack.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField("parentsPredicate");
                field.setAccessible(true);
                return field.get(pack);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            } catch (ReflectiveOperationException | RuntimeException e) {
                return "unreadable";
            }
        }
        return "absent";
    }

    private static String describe(Object pack) {
        try {
            var location = pack.getClass().getMethod("location").invoke(pack);
            return String.valueOf(location);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "<unknown>";
        }
    }
}
