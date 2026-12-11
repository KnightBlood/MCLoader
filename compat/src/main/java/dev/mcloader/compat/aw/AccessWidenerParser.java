package dev.mcloader.compat.aw;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code .accesswidener} 解析器，支持 v1 / v2。
 *
 * <p>刻意不依赖 fabric-accesswidener 库：那个库的 {@code AccessWidener} 类会把结果直接编成 visitor，
 * 我们需要的是「结构化条目 + 自己决定施加时机」，否则没法塞进 NeoForge 的 {@code ClassProcessor} 图。
 *
 * <p>格式（v2）：
 * <pre>
 * accessWidener   v2   official
 * # 注释
 * accessible           class  a/b/C
 * accessible           method a/b/C m (I)V
 * accessible           field  a/b/C f I
 * extendable           class  a/b/C
 * extendable           method a/b/C m ()V
 * mutable              field  a/b/C f I
 * transitive-accessible class a/b/C
 * </pre>
 */
public final class AccessWidenerParser {

    private AccessWidenerParser() {}

    public static AccessWidenerFile parse(String source, Reader reader) throws IOException {
        var br = reader instanceof BufferedReader b ? b : new BufferedReader(reader);

        int version = -1;
        String namespace = null;
        boolean classTweaker = false;
        var entries = new ArrayList<AccessWidenerEntry>();
        var lineNo = 0;
        String line;

        while ((line = br.readLine()) != null) {
            lineNo++;
            line = stripComment(line).trim();
            if (line.isEmpty()) {
                continue;
            }

            if (version < 0) {
                var parts = line.split("\\s+");
                if (parts.length != 3
                        || (!"accessWidener".equals(parts[0]) && !"classTweaker".equals(parts[0]))) {
                    throw new AccessWidenerFormatException(source, lineNo,
                            "expected header 'accessWidener|classTweaker <v1|v2> <namespace>', got '" + line + "'");
                }
                classTweaker = "classTweaker".equals(parts[0]);
                version = switch (parts[1]) {
                    case "v1" -> 1;
                    case "v2" -> 2;
                    default -> throw new AccessWidenerFormatException(source, lineNo,
                            "unsupported access widener version '" + parts[1] + "'");
                };
                namespace = parts[2];
                continue;
            }

            entries.add(parseDirective(source, lineNo, version, classTweaker, line));
        }

        if (version < 0) {
            throw new AccessWidenerFormatException(source, 1, "missing 'accessWidener' header");
        }
        return new AccessWidenerFile(source, version, namespace, entries);
    }

    private static AccessWidenerEntry parseDirective(
            String source, int lineNo, int version, boolean classTweaker, String line) {
        var transitive = false;
        if (line.startsWith("transitive-")) {
            // classTweaker v1 也允许传递性指令；AW v1 不允许。
            if (version < 2 && !classTweaker) {
                throw new AccessWidenerFormatException(source, lineNo, "'transitive-' requires access widener v2");
            }
            transitive = true;
            line = line.substring("transitive-".length());
        }

        var parts = line.split("\\s+");
        if (parts.length < 2) {
            throw new AccessWidenerFormatException(source, lineNo, "incomplete directive '" + line + "'");
        }

        if ("inject-interface".equals(parts[0])) {
            if (parts.length != 3) {
                throw new AccessWidenerFormatException(source, lineNo,
                        "expected 'inject-interface <class> <interface>', got " + parts.length + " tokens");
            }
            // classTweaker 的 interface 名可能带泛型签名，例如 Foo<T>；
            // class file 的 interfaces[] 只能放原始内部名。
            var interfaceName = parts[2];
            var generic = interfaceName.indexOf('<');
            if (generic >= 0) {
                interfaceName = interfaceName.substring(0, generic);
            }
            return new AccessWidenerEntry(
                    AccessWidenerEntry.Kind.INTERFACE,
                    AccessWidenerEntry.Access.ACCESSIBLE,
                    transitive,
                    parts[1],
                    interfaceName,
                    "");
        }
        if ("extend-enum".equals(parts[0])) {
            throw new AccessWidenerFormatException(source, lineNo,
                    "'extend-enum' is not supported by this bridge; Fabric enum extensions require "
                            + "NeoForge's RuntimeEnumExtender and a dedicated mapping pass");
        }

        var access = switch (parts[0]) {
            case "accessible" -> AccessWidenerEntry.Access.ACCESSIBLE;
            case "extendable" -> AccessWidenerEntry.Access.EXTENDABLE;
            case "mutable" -> AccessWidenerEntry.Access.MUTABLE;
            default -> throw new AccessWidenerFormatException(source, lineNo,
                    "unknown access modifier '" + parts[0] + "'");
        };
        // classTweaker 的 v1 头仍然使用 AW v2 的访问权限词汇（实际文件里就有 mutable field）。
        if (version < 2 && !classTweaker && access != AccessWidenerEntry.Access.ACCESSIBLE) {
            throw new AccessWidenerFormatException(source, lineNo,
                    "'" + parts[0] + "' requires access widener v2");
        }

        var kind = switch (parts[1]) {
            case "class" -> AccessWidenerEntry.Kind.CLASS;
            case "method" -> AccessWidenerEntry.Kind.METHOD;
            case "field" -> AccessWidenerEntry.Kind.FIELD;
            default -> throw new AccessWidenerFormatException(source, lineNo,
                    "unknown target type '" + parts[1] + "'");
        };

        // 语义约束：extendable 不作用于字段，mutable 只作用于字段
        if (kind == AccessWidenerEntry.Kind.FIELD && access == AccessWidenerEntry.Access.EXTENDABLE) {
            throw new AccessWidenerFormatException(source, lineNo, "'extendable' does not apply to fields, use 'mutable'");
        }
        if (kind != AccessWidenerEntry.Kind.FIELD && access == AccessWidenerEntry.Access.MUTABLE) {
            throw new AccessWidenerFormatException(source, lineNo, "'mutable' only applies to fields");
        }

        if (kind == AccessWidenerEntry.Kind.CLASS) {
            if (parts.length != 3) {
                throw new AccessWidenerFormatException(source, lineNo,
                        "expected 'class <owner>', got " + parts.length + " tokens");
            }
            return new AccessWidenerEntry(kind, access, transitive, parts[2], "", "");
        }

        if (parts.length != 5) {
            throw new AccessWidenerFormatException(source, lineNo,
                    "expected '" + parts[1] + " <owner> <name> <descriptor>', got " + parts.length + " tokens");
        }
        return new AccessWidenerEntry(kind, access, transitive, parts[2], parts[3], parts[4]);
    }

    private static String stripComment(String line) {
        var hash = line.indexOf('#');
        return hash < 0 ? line : line.substring(0, hash);
    }
}
