import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

import dev.mcloader.compat.aw.AccessWidenerEntry;
import dev.mcloader.compat.aw.AccessWidenerFile;
import dev.mcloader.compat.aw.AccessWidenerParser;

/**
 * 离线校验「Block/BlockState 接口注入改挂」这条改动。
 *
 * <p>背景：{@code fabric-block-api-v1.classtweaker} 把 {@code FabricBlock}/{@code FabricBlockState}
 * 注入到 {@code Block}/{@code BlockState}，而 NeoForge 让这两个类实现了
 * {@code IBlockExtension}/{@code IBlockStateExtension}，两边都声明了同签名的
 * {@code getAppearance} default。JVM 解析时抛
 * {@code IncompatibleClassChangeError: Conflicting default methods}
 * （实测由 AE2 的 {@code FacadeBuilder} 触发）。
 *
 * <p>改法对齐 ForgifiedFabricAPI：把注入目标换成 NeoForge 的扩展接口，
 * 使 Fabric 接口成为 NeoForge 接口的父接口，子接口 default 变成 most specific。
 *
 * <p>校验重点：
 * <ol>
 *   <li>两条 {@code transitive-inject-interface} 的 owner 确实改成了 NeoForge 扩展接口；</li>
 *   <li>同文件里无关的条目（{@code BlockBehaviour$Properties}）一字未动；</li>
 *   <li>kind/access/transitive/name 全部保留——只换 owner，不改变语义强度。</li>
 * </ol>
 */
public final class Verify16 {

    private static final String TWEAKER = "fabric-block-api-v1.classtweaker";

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Verify16 <fabric-block-api-v1.jar>");
            System.exit(2);
        }

        AccessWidenerFile raw;
        try (ZipFile z = new ZipFile(args[0])) {
            var e = z.getEntry(TWEAKER);
            if (e == null) {
                throw new IllegalStateException("missing " + TWEAKER + " in " + args[0]);
            }
            try (var in = z.getInputStream(e)) {
                raw = AccessWidenerParser.parse(args[0] + "!" + TWEAKER, new InputStreamReader(in, StandardCharsets.UTF_8));
            }
        }

        System.out.println("  before: " + raw.entries().size() + " entr" + (raw.entries().size() == 1 ? "y" : "ies"));
        for (var entry : raw.entries()) {
            System.out.println("    - " + entry.display());
        }

        var filtered = filter(raw);
        if (filtered == null) {
            throw new AssertionError("filter returned null (all entries dropped?)");
        }

        System.out.println("  after:");
        for (var entry : filtered.entries()) {
            System.out.println("    - " + entry.display());
        }

        expectOwner(filtered, "net/fabricmc/fabric/api/block/v1/FabricBlock",
                "net/neoforged/neoforge/common/extensions/IBlockExtension");
        expectOwner(filtered, "net/fabricmc/fabric/api/block/v1/FabricBlockState",
                "net/neoforged/neoforge/common/extensions/IBlockStateExtension");
        expectOwner(filtered, "net/fabricmc/fabric/api/block/v1/FabricBlock$FabricProperties",
                "net/minecraft/world/level/block/state/BlockBehaviour$Properties");

        if (filtered.entries().size() != raw.entries().size()) {
            throw new AssertionError("entry count changed: " + raw.entries().size() + " -> " + filtered.entries().size());
        }

        System.out.println("Verify16 OK: 3 retarget checks passed");
    }

    private static void expectOwner(AccessWidenerFile file, String iface, String expectedOwner) {
        for (var entry : file.entries()) {
            if (!iface.equals(entry.name())) {
                continue;
            }
            if (!expectedOwner.equals(entry.owner())) {
                throw new AssertionError("owner of " + iface + " = " + entry.owner() + " (expected " + expectedOwner + ")");
            }
            if (entry.kind() != AccessWidenerEntry.Kind.INTERFACE || !entry.transitive()) {
                throw new AssertionError("semantics of " + iface + " changed: kind=" + entry.kind() + " transitive=" + entry.transitive());
            }
            return;
        }
        throw new AssertionError("no entry injecting " + iface);
    }

    private static AccessWidenerFile filter(AccessWidenerFile file) throws Exception {
        Class<?> owner = Class.forName("dev.mcloader.compat.DualLoaderProcessorProvider");
        Method m = owner.getDeclaredMethod("filterEntries", AccessWidenerFile.class);
        m.setAccessible(true);
        return (AccessWidenerFile) m.invoke(null, file);
    }
}
