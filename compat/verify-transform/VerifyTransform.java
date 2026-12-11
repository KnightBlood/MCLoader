import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * 离线校验 ToolAgent 里的字节码改写：改完之后栈映射帧必须仍然自洽，
 * 否则 JVM 会在类校验阶段抛 VerifyError，而那时已经是 40 秒启动之后了。
 */
public final class VerifyTransform {
    private static byte[] readEntry(ZipFile zip, String name) throws Exception {
        ZipEntry e = zip.getEntry(name + ".class");
        if (e == null) {
            throw new IllegalStateException("missing " + name);
        }
        try (var in = zip.getInputStream(e)) {
            return in.readAllBytes();
        }
    }

    private static byte[] call(String method, byte[] in) throws Exception {
        Method m = Class.forName("dev.mcloader.compat.ToolAgent")
                .getDeclaredMethod(method, byte[].class);
        m.setAccessible(true);
        return (byte[]) m.invoke(null, (Object) in);
    }

    public static void main(String[] args) throws Exception {
        try (ZipFile zip = new ZipFile(args[0])) {
            String[] targets = {
                "net/fabricmc/fabric/impl/networking/AbstractChanneledNetworkAddon",
                "net/fabricmc/fabric/impl/networking/server/ServerConfigurationNetworkAddon",
                "net/fabricmc/fabric/impl/networking/server/ServerPlayNetworkAddon",
                "net/fabricmc/fabric/impl/networking/client/ClientCommonNetworkAddon",
            };
            int failures = 0;
            for (String target : targets) {
                byte[] original = readEntry(zip, target);
                byte[] out = original;
                if (target.endsWith("AbstractChanneledNetworkAddon")) {
                    byte[] a = call("rewriteFabricRegistrationPayloads", out);
                    if (a != null) {
                        out = a;
                    }
                    byte[] b = call("rewriteRegistrationPayloadCallers", out);
                    if (b != null) {
                        out = b;
                    }
                    byte[] c = call("addRegistrationHandleBridge", out);
                    if (c != null) {
                        out = c;
                    }
                } else {
                    byte[] a = call("rewriteRegistrationPayloadCallers", out);
                    if (a != null) {
                        out = a;
                    }
                    byte[] b = call("rewriteNetworkingAccessorCallers", out);
                    if (b != null) {
                        out = b;
                    }
                }
                boolean changed = out != original;
                var sw = new java.io.StringWriter();
                try {
                    CheckClassAdapter.verify(new ClassReader(out), false, new PrintWriter(sw));
                } catch (Throwable t) {
                    sw.write("EXCEPTION: " + t + "\n");
                }
                String report = sw.toString().trim();
                boolean ok = report.isEmpty();
                System.out.printf("%-72s changed=%-5s verify=%s%n",
                        target.substring(target.lastIndexOf('/') + 1), changed, ok ? "OK" : "FAIL");
                if (!ok) {
                    failures++;
                    System.out.println(report);
                }
                if (!changed) {
                    failures++;
                    System.out.println("  !! transformer produced no change");
                }
            }
            System.out.println(failures == 0 ? "ALL OK" : ("FAILURES: " + failures));
            if (failures != 0) {
                System.exit(1);
            }
        }
    }
}
