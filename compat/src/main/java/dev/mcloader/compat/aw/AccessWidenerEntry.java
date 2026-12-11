package dev.mcloader.compat.aw;

import java.util.Objects;

/**
 * 一条 Access Widener 指令。
 *
 * <p>AW 的语义与 AT 的差异集中在这里：
 * <ul>
 *   <li>{@code accessible} —— 与 AT 的 {@code public} 等价，class/method/field 都适用</li>
 *   <li>{@code extendable} —— class 去 final + public；method 去 final + protected。AT 只有 class 有对应（{@code public-f}）</li>
 *   <li>{@code mutable} —— 只对 field 有效，去 final。AT 的 {@code public-f} 也能做到，但语义不同</li>
 *   <li>{@code transitive-} 前缀 —— AT 完全没有的概念，见 {@link FabricAccessWidenerEngine}</li>
 * </ul>
 *
 * @param owner      目标类的内部名（{@code a/b/C} 形式），AW 文件里就是斜杠形式，不做转换
 * @param name       成员名；{@code kind == CLASS} 时为空串
 * @param descriptor JVM 描述符；{@code kind == CLASS} 时为空串
 */
public record AccessWidenerEntry(
        Kind kind,
        Access access,
        boolean transitive,
        String owner,
        String name,
        String descriptor) {

    public AccessWidenerEntry {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(descriptor, "descriptor");
        if (owner.indexOf('.') >= 0) {
            throw new IllegalArgumentException("owner must be an internal name (a/b/C), got " + owner);
        }
    }

    public enum Kind {
        CLASS,
        METHOD,
        FIELD,
        /** Fabric 26.3 {@code classTweaker} 的 inject-interface 指令。 */
        INTERFACE
    }

    public enum Access {
        ACCESSIBLE,
        EXTENDABLE,
        MUTABLE
    }

    /** 用于审计日志与错误信息的可读形式。 */
    public String display() {
        var sb = new StringBuilder();
        if (transitive) {
            sb.append("transitive-");
        }
        if (kind == Kind.INTERFACE) {
            sb.append("inject-interface ").append(owner).append(' ').append(name);
            return sb.toString();
        }
        sb.append(access.name().toLowerCase()).append(' ').append(kind.name().toLowerCase()).append(' ').append(owner);
        if (kind != Kind.CLASS) {
            sb.append(' ').append(name).append(' ').append(descriptor);
        }
        return sb.toString();
    }
}
