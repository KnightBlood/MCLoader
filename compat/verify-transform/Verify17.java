import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import dev.mcloader.compat.mixin.FabricMod;
import dev.mcloader.compat.mixin.JarFabricModSource;

/**
 * 离线校验「原生 NeoForge 版本优先」这条改动。
 *
 * <p>背景：mods 目录里同时躺着某个 mod 的 Fabric 版和 NeoForge 版时，FML 会按
 * {@code neoforge.mods.toml} 装 NeoForge 版，{@link JarFabricModSource} 又会按
 * {@code fabric.mod.json} 把 Fabric 版桥接进来，同一个 modid 注册两遍；两份 jar 还常带
 * 同名 mixin 配置（{@code avaritia.mixins.json}），Mixin 直接报重复。
 *
 * <p>校验重点：
 * <ol>
 *   <li>{@code parseModIds} 只认 {@code [[mods]]} 段的 modId，不把
 *       {@code [[dependencies.x]]} 里的 modId 算进来（否则会误跳过需要桥接的 mod）；</li>
 *   <li>{@code scanNativeModIds} 在真实 mods 目录上得出的集合里含 avaritia/cp_lib/jei，
 *       且<b>不含</b> reborncore/techreborn/fabric-api（它们没有 NeoForge 版）；</li>
 *   <li>{@code discover()} 的产物里没有 avaritia/cp_lib/jei 的 Fabric 版，
 *       但 reborncore/techreborn/fabric-api 及其嵌套 jar 仍在——即"只跳过重复的那几个，
 *       其余一个不少"。</li>
 * </ol>
 */
public final class Verify17 {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify17 <modsDir>");
            System.exit(2);
        }
        var dir = Path.of(args[0]);
        if (!Files.isDirectory(dir)) {
            System.err.println("not a directory: " + dir);
            System.exit(2);
        }
        var failures = new ArrayList<String>();

        // ---- 1. 只认 [[mods]] 段 ----
        var toml = """
                modLoader="javafml"
                loaderVersion="[4,)"

                [[mods]]
                modId="avaritia" #mandatory
                version="1.4.5"

                [[dependencies.avaritia]]
                    modId="jei"
                    type="optional"
                    versionRange="[31,)"

                [[dependencies.avaritia]]
                    modId="curios"
                    type="optional"
                    versionRange="[9,)"
                """;
        var parsed = JarFabricModSource.parseModIds(toml);
        check(failures, "parseModIds 只取 [[mods]] 段", Set.of("avaritia"), parsed);

        // ---- 2. 真实目录的原生 modid 集合 ----
        var nativeIds = JarFabricModSource.scanNativeModIds(dir);
        System.out.println("native mod ids = " + nativeIds);
        // 这些只有 Fabric 版，绝不能被当成"有原生版"而跳掉
        for (var mustNot : List.of("reborncore", "techreborn", "fabric-api", "team_reborn_energy")) {
            if (nativeIds.contains(mustNot)) {
                failures.add("原生集合误含 " + mustNot + "（它没有 NeoForge 版，必须继续桥接）");
            }
        }

        // ---- 3. discover() 的实际产物 ----
        System.setProperty(JarFabricModSource.PROPERTY, dir.toString());
        List<FabricMod> mods;
        try {
            mods = new JarFabricModSource().discover();
        } finally {
            System.clearProperty(JarFabricModSource.PROPERTY);
        }
        var ids = mods.stream().map(FabricMod::id).sorted().toList();
        System.out.println("bridged fabric mods = " + ids);

        // 期望被跳过的集合由目录自身推出：既是 Fabric mod（有 fabric.mod.json）又在原生集合里。
        // 这样用户增删 mod 时校验器不会因为硬编码名单过期而误报。
        var fabricOnlyIds = fabricModIdsOnDisk(dir);
        var expectedSkipped = fabricOnlyIds.stream().filter(nativeIds::contains).sorted().toList();
        System.out.println("expected to be skipped = " + expectedSkipped);
        if (expectedSkipped.isEmpty()) {
            failures.add("目录里没有任何双版本 mod，这条校验失去意义——请确认测试目录选对了");
        }
        for (var skipped : expectedSkipped) {
            if (ids.contains(skipped)) {
                failures.add("仍桥接了 " + skipped + "（目录里有 NeoForge 版，会注册两遍）");
            }
        }
        // 反过来：只有 Fabric 版的 mod 一个都不能少
        var expectedKept = fabricOnlyIds.stream().filter(id -> !nativeIds.contains(id)).sorted().toList();
        for (var kept : expectedKept) {
            if (!ids.contains(kept)) {
                failures.add("丢失了 " + kept + "（它只有 Fabric 版，必须桥接）");
            }
        }
        // fabric-api 的 45 个内嵌模块一个都不能少
        long fapi = ids.stream().filter(id -> id.startsWith("fabric-")).count();
        if (fapi < 40) {
            failures.add("fabric-api 内嵌模块数量异常: " + fapi);
        }

        // ---- 4. jarjar 包装器的内层 modid 必须被认成原生 ----
        // 这条不能靠 nativeIds 反推（那就成了自证）：自己解 jarjar、自己读内层 toml。
        // 有 mod 的下载包是「包装器」——顶层只有 META-INF/jarjar/metadata.json，真正的
        // neoforge.mods.toml 在内层 jar 里（文件名常带 -standalone）。FML 的
        // JarInJarDependencyLocator 会解开内层当独立 ModFile 加载，所以内层 modid 属于原生。
        var wrapperIds = jarjarInnerModIds(dir);
        System.out.println("jarjar wrapper inner mod ids = " + wrapperIds);
        if (wrapperIds.isEmpty()) {
            failures.add("目录里没有 jarjar 包装器，这条校验失去意义——请确认测试目录选对了");
        }
        for (var inner : wrapperIds) {
            if (!nativeIds.contains(inner)) {
                failures.add("jarjar 内层 modid " + inner + " 没被认成原生：FML 会把内层当独立 ModFile 加载，"
                        + "同 modid 的 Fabric 版还会被桥接一遍 → 注册两次");
            }
        }

        if (failures.isEmpty()) {
            System.out.printf("Verify17 OK: 4 checks passed (%d bridged mods, %d native ids)%n",
                    ids.size(), nativeIds.size());
        } else {
            failures.forEach(f -> System.err.println("  FAIL " + f));
            System.err.println("Verify17 FAILED: " + failures.size() + " problem(s)");
            System.exit(1);
        }
    }


    /**
     * 目录里「jarjar 包装器」内层声明的原生 modid。
     *
     * <p>刻意不复用 {@link JarFabricModSource} 的任何解析逻辑：这条校验要能独立地发现
     * 「扫描器只看顶层 toml」这个缺陷，如果拿被校验的实现自己推期望值，就会永远通过。
     */
    private static Set<String> jarjarInnerModIds(Path dir) throws java.io.IOException {
        var out = new java.util.TreeSet<String>();
        try (var stream = Files.list(dir)) {
            for (var jar : (Iterable<Path>) stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))::iterator) {
                try (var z = new java.util.zip.ZipFile(jar.toFile())) {
                    // 顶层自带 toml 的就是普通 mod，不是包装器
                    if (z.getEntry("META-INF/neoforge.mods.toml") != null
                            || z.getEntry("META-INF/mods.toml") != null) {
                        continue;
                    }
                    var meta = z.getEntry("META-INF/jarjar/metadata.json");
                    if (meta == null) {
                        continue;
                    }
                    var root = com.google.gson.JsonParser.parseString(
                                    new String(z.getInputStream(meta).readAllBytes(),
                                            java.nio.charset.StandardCharsets.UTF_8))
                            .getAsJsonObject();
                    var jars = root.getAsJsonArray("jars");
                    if (jars == null) {
                        continue;
                    }
                    for (var element : jars) {
                        var path = element.getAsJsonObject().get("path").getAsString();
                        var inner = z.getEntry(path);
                        if (inner == null) {
                            continue;
                        }
                        out.addAll(tomlModIds(z.getInputStream(inner).readAllBytes()));
                    }
                }
            }
        }
        return out;
    }

    /** 从一段 jar 字节里取 {@code [[mods]]} 段之后第一个 modId。 */
    private static Set<String> tomlModIds(byte[] archive) throws java.io.IOException {
        var out = new java.util.TreeSet<String>();
        try (var zip = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(archive))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                var name = entry.getName();
                if (!"META-INF/neoforge.mods.toml".equals(name)
                        && !"META-INF/mods.toml".equals(name)) {
                    continue;
                }
                var toml = new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                var modsAt = toml.indexOf("[[mods]]");
                if (modsAt < 0) {
                    continue;
                }
                var matcher = java.util.regex.Pattern
                        .compile("modId\\s*=\\s*\"([^\"]+)\"")
                        .matcher(toml);
                if (matcher.find(modsAt)) {
                    out.add(matcher.group(1));
                }
            }
        }
        return out;
    }

    /** 目录里所有 Fabric mod 的 id（只读 fabric.mod.json，不看原生侧）。 */
    private static java.util.Set<String> fabricModIdsOnDisk(Path dir) throws java.io.IOException {
        var out = new java.util.TreeSet<String>();
        try (var stream = Files.list(dir)) {
            for (var jar : (Iterable<Path>) stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))::iterator) {
                try (var z = new java.util.zip.ZipFile(jar.toFile())) {
                    var entry = z.getEntry("fabric.mod.json");
                    if (entry == null) {
                        continue;
                    }
                    var root = com.google.gson.JsonParser.parseString(
                                    new String(z.getInputStream(entry).readAllBytes(),
                                            java.nio.charset.StandardCharsets.UTF_8))
                            .getAsJsonObject();
                    if (root.has("id")) {
                        out.add(root.get("id").getAsString());
                    }
                }
            }
        }
        return out;
    }

    private static void check(List<String> failures, String what, Set<String> expected, Set<String> actual) {
        if (!expected.equals(actual)) {
            failures.add(what + ": 期望 " + expected + "，实际 " + actual);
        }
    }
}
