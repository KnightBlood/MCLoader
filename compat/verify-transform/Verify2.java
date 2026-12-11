import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.CheckClassAdapter;

public final class Verify2 {
    static byte[] read(ZipFile z, String n) throws Exception {
        var e = z.getEntry(n + ".class");
        if (e == null) throw new IllegalStateException("missing " + n);
        try (var s = z.getInputStream(e)) { return s.readAllBytes(); }
    }
    static byte[] call(String m, byte[] in) throws Exception {
        Method mm = Class.forName("dev.mcloader.compat.ToolAgent").getDeclaredMethod(m, byte[].class);
        mm.setAccessible(true);
        return (byte[]) mm.invoke(null, (Object) in);
    }
    static void check(String label, byte[] bytes) {
        var sw = new java.io.StringWriter();
        try { CheckClassAdapter.verify(new ClassReader(bytes), false, new PrintWriter(sw)); }
        catch (Throwable t) { sw.write("EXCEPTION: " + t + "\n"); }
        String r = sw.toString().trim();
        System.out.printf("%-60s verify=%s%n", label, r.isEmpty() ? "OK" : "FAIL");
        if (!r.isEmpty()) { System.out.println(r); System.exit(1); }
    }
    public static void main(String[] a) throws Exception {
        try (ZipFile fapi = new ZipFile(a[0]); ZipFile neo = new ZipFile(a[1])) {
            byte[] p = call("recordFabricPayloadIds", read(fapi, "net/fabricmc/fabric/impl/networking/PayloadTypeRegistryImpl"));
            check("PayloadTypeRegistryImpl", p);
            byte[] n = call("relaxNeoForgePayloadGate", read(neo, "net/neoforged/neoforge/network/registration/NetworkRegistry"));
            check("NetworkRegistry", n);
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump2"));
            java.nio.file.Files.write(java.nio.file.Path.of("dump2/NetworkRegistry.class"), n);
            java.nio.file.Files.write(java.nio.file.Path.of("dump2/PayloadTypeRegistryImpl.class"), p);
        }
        System.out.println("ALL OK");
    }
}
