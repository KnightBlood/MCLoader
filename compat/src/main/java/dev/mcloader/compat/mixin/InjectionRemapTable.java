package dev.mcloader.compat.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Fabric mixin 注入点重映射表。
 *
 * <p>背景：NeoForge 26.3 对 Minecraft 做了大量 patch（不是通过 mixin，而是直接改字节码）。
 * Fabric mixin 的 {@code @At} 目标经常因此失效——典型情形是某个"标记调用"被 NeoForge 删除，
 * 但语义位置（方法开头 / 结尾 / 某个等价调用）仍然存在。
 *
 * <p>此时正确做法不是禁用整个 mixin（那会丢掉它承载的全部功能），而是把注入点搬到语义等价的位置。
 * 本表就是这个映射的事实来源。
 *
 * <p>格式（properties，键 = {@code 全限定mixin类名#handler方法名}）：
 * <pre>
 *   # 位置类：HEAD / RETURN / TAIL
 *   net.fabricmc...BootstrapMixin#afterInitialize=RETURN
 *   # 调用类：INVOKE:Lowner;name()V
 *   net.fabricmc...FooMixin#bar=INVOKE:Lnet/minecraft/Foo;baz()V
 *   # 字段类：FIELD:Lowner;name:Ldesc;
 *   net.fabricmc...FooMixin#qux=FIELD:Lnet/minecraft/Foo;field:I
 *   # 移除：DROP:理由（理由必填）
 *   net.fabricmc...FooMixin#gone=DROP:该调用已被 NeoForge 整体删除，且其语义由 X 原生提供
 * </pre>
 *
 * <p>{@code DROP} 是最后手段，不是逃生门。它只适用于一种情形：handler 所依附的字节码被
 * NeoForge 整段删掉，方法里再没有任何等价锚点，同时该 handler 想达成的效果已由 NeoForge
 * 的原生实现覆盖。理由写进 properties 的注释里，方便以后复核——不允许"为了让启动通过"而 DROP。
 */
public final class InjectionRemapTable {

    /** 键 {@code mixin#handler} -> 重映射目标。 */
    private final Map<String, Remap> entries;

    private InjectionRemapTable(Map<String, Remap> entries) {
        this.entries = entries;
    }

    public static InjectionRemapTable empty() {
        return new InjectionRemapTable(Map.of());
    }

    public static InjectionRemapTable load(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return empty();
        }
        try (InputStream in = Files.newInputStream(file)) {
            return load(in);
        }
    }

    /**
     * 从任意输入流读表。供"表打包进 jar、用 {@code getResourceAsStream} 取"的路径使用，
     * 这样正式启动不再需要额外的 {@code -Dmcloader.mixinRemap=<file>} 参数。
     */
    public static InjectionRemapTable load(InputStream in) throws IOException {
        if (in == null) {
            return empty();
        }
        var props = new Properties();
        props.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        var map = new LinkedHashMap<String, Remap>();
        for (String key : props.stringPropertyNames()) {
            String raw = props.getProperty(key, "").trim();
            if (raw.isEmpty()) {
                continue;
            }
            Remap remap = Remap.parse(raw);
            if (remap != null) {
                map.put(key.trim(), remap);
            }
        }
        return new InjectionRemapTable(map);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** 该 mixin 类是否有任何需要改写的 handler。 */
    public boolean affects(String mixinClass) {
        for (String key : entries.keySet()) {
            if (key.startsWith(mixinClass + "#")) {
                return true;
            }
        }
        return false;
    }

    public Remap lookup(String mixinClass, String handler) {
        return entries.get(mixinClass + "#" + handler);
    }

    /**
     * 带描述符的查找：先精确匹配 {@code mixin#name(desc)}，再退回 {@code mixin#name}。
     *
     * <p>必须支持描述符的原因：Mixin 里允许同名 handler（例如 LevelChunkMixin 有三个
     * {@code onRemoveBlockEntity}，分别挂在 setBlockEntity / removeBlockEntity /
     * getBlockEntity 上）。按名 DROP 会把锚点仍然存活的 handler 一起误杀，
     * 导致 {@code ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD} 这类公开事件整体失效。
     */
    public Remap lookup(String mixinClass, String handler, String desc) {
        if (desc != null) {
            // MethodNode.desc 是完整描述符（含首尾括号），直接拼在 handler 后面；
            // 再包一层括号会变成 name((...))，永远匹配不上。
            String suffix = desc.startsWith("(") ? desc : "(" + desc + ")";
            Remap exact = entries.get(mixinClass + "#" + handler + suffix);
            if (exact != null) {
                return exact;
            }
        }
        return lookup(mixinClass, handler);
    }

    public int size() {
        return entries.size();
    }

    /** 一条重映射规则。 */
    public record Remap(Kind kind, String target) {

        public enum Kind { POSITION, INVOKE, FIELD, NEW, METHOD, DROP, DROP_METHOD, HANDLER_DESC, INVOKE_SLICE, SHADOW_RENAME }

        static Remap parse(String raw) {
            String upper = raw.toUpperCase(java.util.Locale.ROOT);
            if (upper.equals("HEAD") || upper.equals("RETURN") || upper.equals("TAIL")) {
                return new Remap(Kind.POSITION, upper);
            }
            if (raw.startsWith("INVOKE_SLICE:")) {
                // 格式：INVOKE_SLICE:<@At 的 INVOKE target>|<slice 上界的 FIELD target>
                // 在注入注解上设置 @At(value=INVOKE, target=左半) 并写入
                // slice(to=@At(FIELD, 右半, GETFIELD))。用于 NeoForge 把目标调用
                // 提前到方法开头后，用上界圈定唯一命中点（方案对齐 ForgifiedFabricAPI）。
                String value = raw.substring("INVOKE_SLICE:".length()).trim();
                if (!value.contains("|")) {
                    throw new IllegalArgumentException("INVOKE_SLICE requires '<invoke-target>|<slice-to-field>': " + raw);
                }
                return new Remap(Kind.INVOKE_SLICE, value);
            }
            if (raw.startsWith("HANDLER_DESC")) {
                // 格式 1：HANDLER_DESC:<新描述符>  —— 只改 handler 描述符
                // 格式 2：HANDLER_DESC@<注入目标方法>:<新描述符> —— 同时把注解的 method 换过去
                // 格式 3：HANDLER_DESC:INVOKE:<新@At target>|<新描述符>[|<槽位覆盖>]
                //          —— 复合：@At 与描述符一起换（描述符分隔符是语法一部分，剥掉）
                String value = raw.substring("HANDLER_DESC".length());
                if (value.startsWith(":")) {
                    value = value.substring(1);
                }
                // 格式 1（纯描述符）不含冒号；只有格式 2（@method:desc）必须有冒号
                if (value.isEmpty()) {
                    throw new IllegalArgumentException("HANDLER_DESC requires a descriptor: " + raw);
                }
                return new Remap(Kind.HANDLER_DESC, value.trim());
            }
            if (raw.startsWith("SHADOW_RENAME:")) {
                // 键 = mixin类#shadow字段名，值 = 目标类字段名。直接重命名 mixin 的
                // @Shadow 字段并同步方法体引用（owner 为 mixin 类自身的 GET/PUTFIELD）。
                // 场景：目标类字段改名（如 GuiRenderer.pictureInPictureRenderers ->
                // pictureInPictureRendererPools）。@Shadow(alias=...) 方案实测不被
                // attachFields 的 alias fallback 覆盖（0.17.5 fork），直接改名最可靠。
                String value = raw.substring("SHADOW_RENAME:".length()).trim();
                if (value.isEmpty()) {
                    throw new IllegalArgumentException("SHADOW_RENAME requires a field name: " + raw);
                }
                return new Remap(Kind.SHADOW_RENAME, value);
            }
            if (raw.startsWith("INVOKE:")) {
                return new Remap(Kind.INVOKE, raw.substring("INVOKE:".length()).trim());
            }
            if (raw.startsWith("FIELD:")) {
                return new Remap(Kind.FIELD, raw.substring("FIELD:".length()).trim());
            }
            if (raw.startsWith("NEW:")) {
                return new Remap(Kind.NEW, raw.substring("NEW:".length()).trim());
            }
            if (raw.startsWith("METHOD:")) {
                String method = raw.substring("METHOD:".length()).trim();
                if (method.isEmpty()) {
                    throw new IllegalArgumentException("METHOD requires a target method: " + raw);
                }
                return new Remap(Kind.METHOD, method);
            }
            if (raw.startsWith("DROP_METHOD:")) {
                // 删除 mixin 类的任意方法（无注入注解守卫）。场景：FFAPI 在源码层删除
                // 与 NeoForge 原生实现冲突的接口方法 override（如 SingleVariant.
                // createGeometryKey——NeoForge 已有该方法的类实现，隐式 overwrite 冲突）。
                String reason = raw.substring("DROP_METHOD:".length()).trim();
                if (reason.isEmpty()) {
                    throw new IllegalArgumentException("DROP_METHOD requires a reason: " + raw);
                }
                return new Remap(Kind.DROP_METHOD, reason);
            }
            if (raw.startsWith("DROP:")) {
                String reason = raw.substring("DROP:".length()).trim();
                if (reason.isEmpty()) {
                    // 没有理由的 DROP 就是"为了跑通而删代码"，直接拒绝加载。
                    throw new IllegalArgumentException("DROP requires a reason: " + raw);
                }
                return new Remap(Kind.DROP, reason);
            }
            return null;
        }

        /** 用于日志。 */
        public String describe() {
            return kind == Kind.DROP ? "DROP (" + target + ")" : kind + " " + target;
        }
    }

    /** 便于测试：从多行文本构造。 */
    public static InjectionRemapTable fromLines(List<String> lines) {
        var map = new LinkedHashMap<String, Remap>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            Remap remap = Remap.parse(trimmed.substring(eq + 1).trim());
            if (remap != null) {
                map.put(trimmed.substring(0, eq).trim(), remap);
            }
        }
        return new InjectionRemapTable(map);
    }

    public List<String> keys() {
        return new ArrayList<>(entries.keySet());
    }
}
