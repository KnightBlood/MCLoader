import java.lang.reflect.Method;
import java.util.zip.ZipFile;
public final class Dump {
    public static void main(String[] a) throws Exception {
        byte[] in;
        try (ZipFile z = new ZipFile(a[0])) {
            try (var s = z.getInputStream(z.getEntry(a[1] + ".class"))) { in = s.readAllBytes(); }
        }
        for (String m : new String[]{"rewriteFabricRegistrationPayloads","rewriteRegistrationPayloadCallers","addRegistrationHandleBridge"}) {
            Method mm = Class.forName("dev.mcloader.compat.ToolAgent").getDeclaredMethod(m, byte[].class);
            mm.setAccessible(true);
            byte[] o = (byte[]) mm.invoke(null, (Object) in);
            if (o != null) in = o;
        }
        String base = a[1].substring(a[1].lastIndexOf('/')+1);
        java.nio.file.Files.createDirectories(java.nio.file.Path.of(a[2]));
        java.nio.file.Files.write(java.nio.file.Path.of(a[2], base + ".class"), in);
        System.out.println("written " + a[2] + "/" + base + ".class (" + in.length + " bytes)");
    }
}
