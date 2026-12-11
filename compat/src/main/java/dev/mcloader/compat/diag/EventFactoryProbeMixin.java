package dev.mcloader.compat.diag;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 打印运行时真正被加载的 {@code EventFactory}：来源 jar、类加载器、方法表。
 *
 * <p>挂 {@code createWithPhases}：它是 public static 且**新旧版本都有**，
 * 在 {@code EventFactory} 第一次被使用时一定会走到。
 * （不能挂 {@code <clinit>}：该类只有编译期常量，没有 {@code <clinit>}，
 * 实测会抛 {@code InvalidInjectionException} 崩客户端。）
 *
 * <p>只在 {@code -Dmcloader.diag.eventfactory=true} 时打印。
 */
@Mixin(targets = "net.fabricmc.fabric.api.event.EventFactory")
public class EventFactoryProbeMixin {

    private static final String PROPERTY = "mcloader.diag.eventfactory";
    private static boolean done;

    @Inject(method = "createWithPhases", at = @At("HEAD"), require = 0)
    private static void mcloader$probe(CallbackInfoReturnable<Object> cir) {
        if (done || !Boolean.getBoolean(PROPERTY)) {
            return;
        }
        done = true;
        try {
            Class<?> self = Class.forName("net.fabricmc.fabric.api.event.EventFactory",
                    false, EventFactoryProbeMixin.class.getClassLoader());
            var src = self.getProtectionDomain().getCodeSource();
            System.out.println("[MCLoader/EFProbe] code source: "
                    + (src == null ? "<bootstrap>" : src.getLocation()));
            System.out.println("[MCLoader/EFProbe] loader: " + self.getClassLoader());
            System.out.println("[MCLoader/EFProbe] methods:");
            for (var mm : self.getDeclaredMethods()) {
                if (mm.getName().startsWith("create") || mm.getName().equals("invalidate")) {
                    System.out.println("[MCLoader/EFProbe]   " + mm.getName()
                            + "(" + java.util.Arrays.toString(mm.getParameterTypes()) + ")");
                }
            }
        } catch (Throwable t) {
            System.out.println("[MCLoader/EFProbe] probe failed: " + t);
        }
    }
}
