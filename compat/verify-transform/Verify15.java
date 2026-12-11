import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import com.google.gson.JsonParser;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 离线校验「创造页签分页让位」这套改动。
 *
 * <p>背景：NeoForge 自带创造页分页（{@code pages}/{@code currentPage}/{@code CreativeTabsScreenPage}），
 * Fabric 的 {@code fabric-creative-tab-api-v1} 在客户端又实现了一套。两套同时生效时，
 * 用户看到窗口上方和窗口右上角各有一套翻页箭头；更糟的是 Fabric 那套的
 * {@code extractTabButton}/{@code checkTabClicked}/{@code selectTab} 注入用
 * 它自己的静态 {@code currentPage}（恒为 0）判断可见性，把 NeoForge 第 2 页上的
 * mod 页签判成不可见 —— 渲染被 cancel、点击返回 false。
 *
 * <p>所以改动是两条腿：
 * <ol>
 *   <li>{@code FabricMixinConfigBridge.DEFAULT_DISABLED_MIXIN_CLASSES} 让 Fabric 那三处让位；</li>
 *   <li>工具自带的 {@code mcloader-ffapi-creativetab.mixins.json} 把
 *       {@code FabricCreativeModeInventoryScreen} 的实现按 NeoForge 的 pages 语义补回来。</li>
 * </ol>
 *
 * <p>这个校验器只做"不需要跑游戏就能确定"的部分：
 * <ul>
 *   <li>过滤后的配置到底留下了哪些 mixin（不能多杀，{@code CreativeModeTabMixin} 必须留着）；</li>
 *   <li>桥类是否真的声明了接口的全部 10 个方法（少一个就会落到 default 的
 *       {@code AssertionError("Implemented by mixin")}）。</li>
 * </ul>
 */
public final class Verify15 {

    private static final String BRIDGE = "dev.mcloader.compat.ffapi.creativetab.CreativeModeInventoryScreenMixin";
    private static final String IFACE = "net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen";

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: Verify15 <fabric-creative-tab-api-v1.jar> <mcloader-compat-tool.jar>");
            System.exit(2);
        }

        int checks = 0;
        checks += checkMainConfig(args[0]);
        checks += checkClientConfig(args[0]);
        checks += checkToolConfig(args[1]);
        checks += checkBridgeImplementsInterface(args[0], args[1]);

        System.out.println("Verify15 OK: " + checks + " checks passed");
    }

    /** 主配置：只允许留下 CreativeModeTabMixin。 */
    private static int checkMainConfig(String fabricJar) throws Exception {
        String name = "fabric-creative-tab-api-v1.mixins.json";
        byte[] filtered = filter(name, readEntry(fabricJar, name));
        List<String> mixins = strings(filtered, "mixins");

        require(mixins.equals(List.of("CreativeModeTabMixin")),
                "main mixins after filter = " + mixins + " (expected exactly [CreativeModeTabMixin])");
        System.out.println("  main mixins  = " + mixins);
        return 1;
    }

    /** 客户端配置：Fabric 的客户端分页 mixin 必须消失。 */
    private static int checkClientConfig(String fabricJar) throws Exception {
        String name = "fabric-creative-tab-api-v1.client.mixins.json";
        byte[] filtered = filter(name, readEntry(fabricJar, name));
        List<String> client = strings(filtered, "client");

        require(client.isEmpty(), "client mixins after filter = " + client + " (expected empty)");
        System.out.println("  client mixins= " + client);
        return 1;
    }

    /** 工具自带配置：必须恰好注册桥 mixin 一个。 */
    private static int checkToolConfig(String toolJar) throws Exception {
        String name = "mcloader-ffapi-creativetab.mixins.json";
        byte[] content = readEntry(toolJar, name);
        List<String> client = strings(content, "client");

        require(client.equals(List.of("CreativeModeInventoryScreenMixin")),
                "tool client mixins = " + client);
        System.out.println("  tool config  = " + name + " client=" + client);
        return 1;
    }

    /**
     * 桥类必须覆盖接口声明的每一个方法，且描述符逐字一致。
     *
     * <p>这是"手写描述符/漏方法"的唯一可靠拦截点：漏一个方法不会编译失败
     * （接口方法是 default），只会在运行期抛 {@code AssertionError}。
     */
    private static int checkBridgeImplementsInterface(String fabricJar, String toolJar) throws Exception {
        ClassNode iface = readClass(readEntry(fabricJar, IFACE + ".class"));
        ClassNode bridge = readClass(readEntry(toolJar, BRIDGE.replace('.', '/') + ".class"));

        Map<String, String> expected = new LinkedHashMap<>();
        for (MethodNode m : iface.methods) {
            if ((m.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            expected.put(m.name + m.desc, m.name);
        }

        Map<String, String> actual = new LinkedHashMap<>();
        for (MethodNode m : bridge.methods) {
            if ((m.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            actual.put(m.name + m.desc, m.name);
        }

        List<String> missing = new ArrayList<>();
        for (String key : expected.keySet()) {
            if (!actual.containsKey(key)) {
                missing.add(key);
            }
        }

        require(missing.isEmpty(), "bridge is missing interface methods: " + missing);
        require(bridge.interfaces.contains(IFACE),
                "bridge does not declare implements " + IFACE + " (actual " + bridge.interfaces + ")");

        System.out.println("  bridge covers " + expected.size() + " interface method(s)");
        for (String key : expected.keySet()) {
            System.out.println("    - " + key);
        }
        return 1;
    }

    // --- 与 FabricMixinConfigBridge 的私有实现对齐（反射调用，避免复制一份逻辑） ---

    private static byte[] filter(String configName, byte[] content) throws Exception {
        Class<?> bridge = Class.forName("dev.mcloader.compat.mixin.FabricMixinConfigBridge");
        Method m = bridge.getDeclaredMethod("applyConfigOverrides", String.class, byte[].class);
        m.setAccessible(true);
        return (byte[]) m.invoke(null, configName, content);
    }

    // --- 小工具 ---

    private static List<String> strings(byte[] json, String key) {
        var root = JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject();
        var array = root.getAsJsonArray(key);
        List<String> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        for (var element : array) {
            out.add(element.getAsString());
        }
        return out;
    }

    private static byte[] readEntry(String jar, String entry) throws Exception {
        try (ZipFile z = new ZipFile(jar)) {
            var e = z.getEntry(entry);
            if (e == null) {
                throw new IllegalStateException("missing " + entry + " in " + jar);
            }
            try (var in = z.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static ClassNode readClass(byte[] bytes) throws java.io.IOException {
        ClassNode node = new ClassNode();
        new ClassReader(new ByteArrayInputStream(bytes)).accept(node, 0);
        return node;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
