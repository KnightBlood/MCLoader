import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.CheckClassAdapter;

public final class Verify4 {
    static byte[] read(ZipFile z, String n) throws Exception {
        var e = z.getEntry(n + ".class");
        if (e == null) throw new IllegalStateException("missing " + n);
        try (var s = z.getInputStream(e)) { return s.readAllBytes(); }
    }
    static byte[] call(String m, byte[] in, String[] dirs) throws Exception {
        Method mm = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod(m, byte[].class, String[].class);
        mm.setAccessible(true);
        return (byte[]) mm.invoke(null, in, dirs);
    }
    static void run(ZipFile z, String cls, String[] dirs) throws Exception {
        byte[] out = call("installFabricPayloadProviders", read(z, cls), dirs);
        if (out == null) { System.out.printf("%-40s NO CHANGE%n", cls); System.exit(1); }
        var sw = new java.io.StringWriter();
        try { CheckClassAdapter.verify(new ClassReader(out), false, new PrintWriter(sw)); }
        catch (Throwable t) { sw.write("EXCEPTION: " + t + "\n"); }
        String r = sw.toString().trim();
        System.out.printf("%-40s verify=%s%n", cls.substring(cls.lastIndexOf('/')+1), r.isEmpty() ? "OK" : "FAIL");
        if (!r.isEmpty()) { System.out.println(r); System.exit(1); }
        java.nio.file.Files.createDirectories(java.nio.file.Path.of("dump4"));
        java.nio.file.Files.write(java.nio.file.Path.of("dump4", cls.substring(cls.lastIndexOf('/')+1) + ".class"), out);
    }
    public static void main(String[] a) throws Exception {
        try (ZipFile mc = new ZipFile(a[0])) {
            run(mc, "net/minecraft/network/protocol/common/ClientboundCustomPayloadPacket", new String[]{"CLIENTBOUND_PLAY","CLIENTBOUND_CONFIGURATION"});
            run(mc, "net/minecraft/network/protocol/common/ServerboundCustomPayloadPacket", new String[]{"SERVERBOUND"});
        }
        System.out.println("ALL OK");
    }
}
