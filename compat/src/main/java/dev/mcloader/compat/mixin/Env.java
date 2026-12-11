package dev.mcloader.compat.mixin;

/** mixin 配置项的生效环境，对应 fabric.mod.json 的 {@code environment} 字段。 */
public enum Env {
    UNIVERSAL,
    CLIENT,
    SERVER;

    public boolean matches(Env side) {
        return this == UNIVERSAL || this == side;
    }

    public static Env parse(String raw) {
        if (raw == null || "*".equals(raw) || "universal".equals(raw)) {
            return UNIVERSAL;
        }
        return switch (raw.toLowerCase()) {
            case "client" -> CLIENT;
            case "server" -> SERVER;
            default -> throw new IllegalArgumentException("Unknown environment '" + raw + "'");
        };
    }
}
