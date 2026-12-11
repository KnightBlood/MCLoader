package dev.mcloader.compat.tools;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * 静态扫描所有 mixin 类，建立"目标方法 → 操作它的 mixin"反向索引。
 *
 * <p>这是"让两套 mixin 正确叠加"的事实基础：只有先知道<b>谁在改哪个方法、用什么方式改</b>，
 * 才能判断冲突是真冲突（两个 {@code @Overwrite}）还是可叠加（{@code @Inject} + {@code @Redirect}）。
 *
 * <p>不依赖 Mixin 运行时，纯读 class 文件的注解，因此可以在启动前离线跑。
 */
public final class MixinConflictScanner {

    /** 会"独占"目标方法的注解——两个 mixin 同时对同一方法用它就会冲突。 */
    private static final Set<String> EXCLUSIVE = Set.of("Overwrite");

    /** 有明确 target 方法的注解。 */
    private static final Set<String> TARGETING = Set.of(
            "Inject", "Redirect", "ModifyArg", "ModifyArgs", "ModifyVariable",
            "ModifyConstant", "ModifyExpressionValue", "ModifyReceiver", "ModifyReturnValue",
            "WrapOperation", "WrapWithCondition", "WrapMethod", "Overwrite");

    private MixinConflictScanner() {}

    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("usage: MixinConflictScanner <out.json> <jar-or-dir>...");
            System.exit(2);
        }
        Path out = Path.of(args[0]);
        List<Path> roots = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            roots.add(Path.of(args[i]));
        }

        var jars = new ArrayList<Path>();
        for (Path root : roots) {
            if (Files.isDirectory(root)) {
                try (var stream = Files.walk(root)) {
                    stream.filter(p -> p.toString().endsWith(".jar")).forEach(jars::add);
                }
            } else if (root.toString().endsWith(".jar")) {
                jars.add(root);
            }
        }
        System.out.println("scanning " + jars.size() + " jar(s)");

        // mixin 类全名 -> 记录
        var mixins = new TreeMap<String, MixinRecord>();
        // 目标 "owner#method" -> mixin 全名集合
        var targetIndex = new TreeMap<String, Set<String>>();

        for (Path jar : jars) {
            scanJar(jar, mixins);
        }
        for (var e : mixins.entrySet()) {
            for (var handler : e.getValue().handlers) {
                if (handler.targets.isEmpty()) {
                    continue;
                }
                for (String owner : e.getValue().targets) {
                    for (String method : handler.targets) {
                        targetIndex.computeIfAbsent(owner + "#" + method, k -> new TreeSet<>())
                                .add(e.getKey());
                    }
                }
            }
        }

        JsonObject root = new JsonObject();
        root.addProperty("scannedJars", jars.size());
        root.addProperty("mixinCount", mixins.size());

        var mixinsJson = new JsonObject();
        for (var e : mixins.entrySet()) {
            mixinsJson.add(e.getKey(), e.getValue().toJson());
        }
        root.add("mixins", mixinsJson);

        // 冲突候选：同一目标方法被 >=2 个 mixin 操作
        var conflicts = new JsonObject();
        for (var e : targetIndex.entrySet()) {
            if (e.getValue().size() < 2) {
                continue;
            }
            var entry = new JsonObject();
            var arr = new JsonArray();
            e.getValue().forEach(arr::add);
            entry.add("mixins", arr);

            // 是否含独占操作
            boolean exclusive = e.getValue().stream()
                    .map(mixins::get)
                    .filter(java.util.Objects::nonNull)
                    .flatMap(m -> m.handlers.stream())
                    .anyMatch(h -> EXCLUSIVE.contains(h.kind));
            entry.addProperty("hasExclusiveOp", exclusive);
            conflicts.add(e.getKey(), entry);
        }
        root.add("sharedTargets", conflicts);

        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, new GsonBuilder().setPrettyPrinting().create().toJson(root),
                StandardCharsets.UTF_8);
        System.out.println("mixins=" + mixins.size() + " sharedTargets=" + conflicts.size());
        System.out.println("wrote " + out.toAbsolutePath());
    }

    private static void scanJar(Path jar, Map<String, MixinRecord> mixins) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = readAll(in);
                }
                MixinRecord record = parse(bytes, jar.getFileName().toString());
                if (record != null) {
                    mixins.put(record.className, record);
                }
            }
        } catch (IOException e) {
            System.err.println("skip " + jar + ": " + e);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static MixinRecord parse(byte[] bytes, String jarName) {
        var record = new MixinRecord();
        record.jar = jarName;
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(descriptor)) {
                        return null;
                    }
                    record.isMixin = true;
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        @Override
                        public void visit(String name, Object value) {
                            if ("targets".equals(name)) {
                                collectString(value, record.targets);
                            } else if ("value".equals(name) && value instanceof Type type) {
                                record.targets.add(type.getInternalName().replace('/', '.'));
                            }
                        }

                        @Override
                        public AnnotationVisitor visitArray(String name) {
                            return new AnnotationVisitor(Opcodes.ASM9) {
                                @Override
                                public void visit(String ignored, Object value) {
                                    if ("targets".equals(name)) {
                                        collectString(value, record.targets);
                                    } else if ("value".equals(name) && value instanceof Type type) {
                                        record.targets.add(type.getInternalName().replace('/', '.'));
                                    }
                                }
                            };
                        }
                    };
                }

                @Override
                public void visit(int version, int access, String name, String signature,
                        String superName, String[] interfaces) {
                    record.className = name.replace('/', '.');
                }

                @Override
                public MethodVisitor visitMethod(int access, String methodName, String descriptor,
                        String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                            String kind = annotationKind(desc);
                            if (kind == null) {
                                return null;
                            }
                            var handler = new HandlerRecord();
                            handler.name = methodName;
                            handler.kind = kind;
                            return new AnnotationVisitor(Opcodes.ASM9) {
                                @Override
                                public void visit(String name, Object value) {
                                    if ("method".equals(name)) {
                                        collectString(value, handler.targets);
                                    } else if ("at".equals(name) || "value".equals(name)) {
                                        // @At 是嵌套注解，留给 visitAnnotation 处理
                                    }
                                }

                                @Override
                                public AnnotationVisitor visitAnnotation(String name, String d) {
                                    if ("at".equals(name) || "value".equals(name)) {
                                        return atVisitor(handler);
                                    }
                                    return null;
                                }

                                @Override
                                public AnnotationVisitor visitArray(String name) {
                                    if ("method".equals(name)) {
                                        return new AnnotationVisitor(Opcodes.ASM9) {
                                            @Override
                                            public void visit(String ignored, Object value) {
                                                collectString(value, handler.targets);
                                            }
                                        };
                                    }
                                    if ("at".equals(name)) {
                                        return new AnnotationVisitor(Opcodes.ASM9) {
                                            @Override
                                            public AnnotationVisitor visitAnnotation(String ignored, String d) {
                                                return atVisitor(handler);
                                            }
                                        };
                                    }
                                    return null;
                                }

                                @Override
                                public void visitEnd() {
                                    record.handlers.add(handler);
                                }
                            };
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException e) {
            return null;
        }
        if (!record.isMixin) {
            return null;
        }
        // 去掉方法描述符，只留方法名
        for (var handler : record.handlers) {
            var cleaned = new LinkedHashSet<String>();
            for (String target : handler.targets) {
                int paren = target.indexOf('(');
                cleaned.add(paren > 0 ? target.substring(0, paren) : target);
            }
            handler.targets.clear();
            handler.targets.addAll(cleaned);
        }
        return record;
    }

    private static AnnotationVisitor atVisitor(HandlerRecord handler) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String n, Object v) {
                if (!(v instanceof String str)) {
                    return;
                }
                if ("value".equals(n)) {
                    handler.at = str;
                } else if ("target".equals(n)) {
                    handler.atTarget = str;
                }
            }
        };
    }

    private static void collectString(Object value, Set<String> sink) {
        if (value instanceof String s) {
            sink.add(s);
        }
    }

    /**
     * 注入器注解的包前缀。Mixin 本体在 {@code org.spongepowered.asm.mixin}，
     * 但 {@code @WrapOperation} / {@code @ModifyExpressionValue} / {@code @ModifyReceiver} /
     * {@code @ModifyReturnValue} 这些是 MixinExtras 提供的，包名完全不同。
     *
     * <p>早先只认 Mixin 本体前缀，导致 {@code fluid.EntityMixin#checkIfUnderSwimmableFluid}
     * 这类纯 MixinExtras handler 在扫描结果里完全隐身——它明明改了 {@code updateSwimming}，
     * 索引里却查不到。这是必须补的洞，否则"谁在改哪个方法"的事实基础就是残缺的。
     */
    private static final List<String> ANNOTATION_PREFIXES = List.of(
            "Lorg/spongepowered/asm/mixin/",
            "Lcom/llamalad7/mixinextras/injector/",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/",
            "Lcom/llamalad7/mixinextras/sugar/");

    private static String annotationKind(String descriptor) {
        if (descriptor == null || !descriptor.startsWith("L") || !descriptor.endsWith(";")) {
            return null;
        }
        for (String prefix : ANNOTATION_PREFIXES) {
            if (!descriptor.startsWith(prefix)) {
                continue;
            }
            // 取最后一段简单名：.../injector/ModifyExpressionValue;
            String body = descriptor.substring(prefix.length(), descriptor.length() - 1);
            int slash = body.lastIndexOf('/');
            String simple = slash < 0 ? body : body.substring(slash + 1);
            return TARGETING.contains(simple) ? simple : null;
        }
        return null;
    }

    static final class MixinRecord {
        String className;
        String jar;
        boolean isMixin;
        final Set<String> targets = new LinkedHashSet<>();
        final List<HandlerRecord> handlers = new ArrayList<>();

        JsonObject toJson() {
            var obj = new JsonObject();
            obj.addProperty("jar", jar);
            var t = new JsonArray();
            targets.forEach(t::add);
            obj.add("targets", t);
            var hs = new JsonArray();
            for (var h : handlers) {
                var ho = new JsonObject();
                ho.addProperty("handler", h.name);
                ho.addProperty("kind", h.kind);
                if (h.at != null) {
                    ho.addProperty("at", h.at);
                }
                if (h.atTarget != null) {
                    ho.addProperty("atTarget", h.atTarget);
                }
                var ta = new JsonArray();
                h.targets.forEach(ta::add);
                ho.add("targets", ta);
                hs.add(ho);
            }
            obj.add("handlers", hs);
            return obj;
        }
    }

    static final class HandlerRecord {
        String name;
        String kind;
        String at;
        String atTarget;
        final Set<String> targets = new LinkedHashSet<>();
    }

    private static Map<String, Object> unused() {
        return new LinkedHashMap<>();
    }
}
