package dev.mcloader.compat.mixin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * 把 {@link InjectionRemapTable} 的规则应用到 mixin 类的注解上。
 *
 * <p>格式说明见 {@link InjectionRemapTable}。支持位置（HEAD/RETURN/TAIL）、
 * {@code INVOKE}、{@code FIELD}、{@code NEW} 与 {@code DROP}。
 *
 * <p>只改 {@code @At} 的 {@code value} / {@code target}，不碰注入方法的字节码本身，
 * 因此对 mixin 的语义改动是最小的：相当于把"从这里注入"换成"从那里注入"。
 *
 * <p>支持单 {@code @At} 与 {@code @At[]} 两种形态（{@code @Inject} 用数组，
 * {@code @ModifyVariable} 等用单值）。
 */
public final class MixinInjectionRewriter {

    private static final String AT_DESC = "Lorg/spongepowered/asm/mixin/injection/At;";

    /**
     * 带 {@code at} 字段的注入注解。
     *
     * <p>注意包名不是一套：{@code @Inject} / {@code @Redirect} / {@code @ModifyArg} /
     * {@code @ModifyVariable} / {@code @ModifyConstant} 属于 Mixin 本体
     * （{@code org.spongepowered.asm.mixin.injection}），
     * 而 {@code @ModifyExpressionValue} / {@code @ModifyReceiver} / {@code @ModifyReturnValue} /
     * {@code @WrapOperation} / {@code @WrapWithCondition} 属于 MixinExtras
     * （{@code com.llamalad7.mixinextras.injector}）。
     *
     * <p>早先把后三个也写成 Mixin 的包名，结果它们永远匹配不上——表现是
     * {@code fluid.EntityMixin#checkIfUnderSwimmableFluid} 明明 {@code affects=true}
     * 却一条改写都没发生。描述符必须逐字正确，写错不会报错，只会静默失效。
     */
    private static final List<String> ANNOTATIONS_WITH_AT = List.of(
            // Mixin 本体
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            // MixinExtras
            "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapwithcondition/WrapWithCondition;");

    /** lookup miss 诊断开关（-Dmcloader.diagLookup=true），排查 remap 键不匹配。 */
    private static final boolean DIAG_LOOKUP = Boolean.getBoolean("mcloader.diagLookup");

    private MixinInjectionRewriter() {}

    /**
     * @return 实际改写的 handler 数量（0 表示没有命中任何规则）
     */
    public static int rewrite(ClassNode classNode, InjectionRemapTable table, List<String> log) {
        if (table.isEmpty() || classNode.name == null) {
            return 0;
        }
        String mixinClass = classNode.name.replace('/', '.');
        if (!table.affects(mixinClass)) {
            return 0;
        }
        int changed = 0;
        // 类级：@Shadow 字段重命名（目标类字段改名，见 SHADOW_RENAME 解析注释）。
        // 字段与方法同名极少见，且方法循环的 lookup 先走精确 name+desc，不受影响。
        if (classNode.fields != null) {
            for (var field : classNode.fields) {
                InjectionRemapTable.Remap fieldRemap = table.lookup(mixinClass, field.name);
                if (fieldRemap != null
                        && fieldRemap.kind() == InjectionRemapTable.Remap.Kind.SHADOW_RENAME) {
                    int n = renameShadowField(classNode, field, fieldRemap.target());
                    if (n > 0) {
                        changed += n;
                        log.add(mixinClass + "#field:" + field.name + " -> " + fieldRemap.describe());
                    }
                }
            }
        }
        for (var iterator = classNode.methods.iterator(); iterator.hasNext();) {
            MethodNode method = iterator.next();
            // 先按 name+desc 精确匹配（同名 handler 必须区分），再退回按名匹配
            InjectionRemapTable.Remap remap = table.lookup(mixinClass, method.name, method.desc);
            if (remap == null) {
                if (table.affects(mixinClass) && DIAG_LOOKUP && hasInjectionAnnotation(method)) {
                    org.slf4j.LoggerFactory.getLogger("MCLoader/Compat")
                            .info("[MCLoader/Compat] remap lookup miss: " + mixinClass + "#"
                                    + method.name + method.desc);
                }
                continue;
            }
            if (remap.kind() == InjectionRemapTable.Remap.Kind.METHOD) {
                int n = retargetMethod(method, remap.target());
                if (n > 0) {
                    changed += n;
                    log.add(mixinClass + "#" + method.name + " -> " + remap.describe());
                }
                continue;
            }
            if (remap.kind() == InjectionRemapTable.Remap.Kind.HANDLER_DESC) {
                int n = retargetHandlerDescriptor(method, remap.target());
                if (n > 0) {
                    changed += n;
                    log.add(mixinClass + "#" + method.name + " -> " + remap.describe());
                }
                continue;
            }
            if (remap.kind() == InjectionRemapTable.Remap.Kind.DROP_METHOD) {
                // 删任意方法（FFAPI 源码层删除冲突 override 的运行时等价）；
                // 表键人工书写，无注入注解守卫
                iterator.remove();
                changed++;
                log.add(mixinClass + "#" + method.name + " -> " + remap.describe());
                continue;
            }
            if (remap.kind() == InjectionRemapTable.Remap.Kind.DROP) {
                if (hasInjectionAnnotation(method)) {
                    iterator.remove();
                    changed++;
                    log.add(mixinClass + "#" + method.name + " -> " + remap.describe());
                }
                continue;
            }
            int n = applyToMethod(method, remap);
            if (n > 0) {
                changed += n;
                log.add(mixinClass + "#" + method.name + " -> " + remap.describe());
            }
        }
        return changed;
    }

    /**
     * 换注入器的 {@code method} 值。
     *
     * <p>有些 patch 不是换调用点，而是把整个方法体拆成"壳 + 实现"两个方法
     * （典型：NeoForge 把 {@code canGlide()} 拆成 {@code canGlide()} 和
     * {@code canGlide(boolean)}，原逻辑全搬到后者）。此时 {@code @At} 本身有效，
     * 只是它所在的方法不对。@At 在壳方法里一个都匹配不到，必须换 method。
     */
    private static int retargetMethod(MethodNode method, String target) {
        int changed = 0;
        for (var list : new java.util.List<?>[] {method.visibleAnnotations, method.invisibleAnnotations}) {
            if (list == null) {
                continue;
            }
            for (Object item : list) {
                if (!(item instanceof AnnotationNode node) || !ANNOTATIONS_WITH_AT.contains(node.desc)) {
                    continue;
                }
                Object current = get(node, "method");
                if (current == null) {
                    continue;
                }
                set(node, "method", new ArrayList<>(List.of(target)));
                changed++;
            }
        }
        return changed;
    }

    /**
     * INVOKE_SLICE：改写 @At 为指定 INVOKE 目标，并在注入注解上写入
     * {@code slice(to=@At(FIELD, target, GETFIELD))} 上界（覆盖已有的 slice）。
     *
     * <p>方案来自 ForgifiedFabricAPI 的 LevelChunkMixin：NeoForge 把
     * {@code blockEntities.remove(pos)} 提前到 getBlockEntity 方法开头后，
     * 原版"from=createBlockEntity"的下界 slice 失效，改用"到
     * pendingBlockEntities GETFIELD 为止"的上界，可唯一圈定方法开头的
     * 懒清理 remove，且不误伤 pendingBlockEntities 的 remove。
     */
    private static int applyInvokeWithSlice(AnnotationNode annotation, String target) {
        String[] parts = target.split("\\|", 2);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return 0;
        }
        // remap 表语法里可带 kind 前缀，@At target 只认 owner;name:desc 本体
        String invokeTarget = parts[0].startsWith("INVOKE:") ? parts[0].substring("INVOKE:".length()) : parts[0];
        String fieldTarget = parts[1].startsWith("FIELD:") ? parts[1].substring("FIELD:".length()) : parts[1];
        if (invokeTarget.isBlank() || fieldTarget.isBlank()) {
            return 0;
        }
        boolean changed = false;
        Object at = get(annotation, "at");
        if (at instanceof AnnotationNode single) {
            set(single, "value", "INVOKE");
            set(single, "target", invokeTarget);
            remove(single, "ordinal");
            changed = true;
        } else if (at instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof AnnotationNode node) {
                    set(node, "value", "INVOKE");
                    set(node, "target", invokeTarget);
                    remove(node, "ordinal");
                    changed = true;
                }
            }
        }
        if (!changed) {
            return 0;
        }
        var sliceTo = new AnnotationNode(AT_DESC);
        sliceTo.values = new ArrayList<>(List.of(
                "value", "FIELD",
                "target", fieldTarget,
                "opcode", org.objectweb.asm.Opcodes.GETFIELD));
        var slice = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Slice;");
        slice.values = new ArrayList<>(List.of("to", sliceTo));
        set(annotation, "slice", slice);
        return 1;
    }

    /**
     * 改写 handler 方法的描述符（可同时重定向注入目标方法）。
     *
     * <p>背景：NeoForge 把原方法逻辑包进 lambda 后，@Redirect handler 声明的
     * "目标方法参数" 是主方法的参数表，而 lambda 只捕获部分局部变量，参数表不同，
     * Mixin 校验时直接拒绝。典型错误日志里会给出 Expected signature。
     *
     * <p>target 格式：{@code <新描述符>} 或 {@code @<注入目标方法>:<新描述符>}。
     * 新描述符里的参数与旧描述符按类型一一对应（任一类型在旧参数中出现多次则拒绝，
     * 防止错配破坏方法体）；被删参数假设未被方法体使用，若字节码访问到则拒绝改写；
     * 方法体里的本地变量随槽位差整体平移。
     */
    private static int retargetHandlerDescriptor(MethodNode method, String target) {
        // 复合格式：INVOKE:<新@At target>|<新描述符>[|<槽位覆盖>] —— @At 指向的调用点
        // 参数表变了（如 collectParts 2 参→5 参）时，target 与 handler 描述符必须
        // 一起换；槽位覆盖（如 "4=5"）用于按序配对无法表达的语义修正。
        // 注意：所有段必须在 Type.getMethodType(newDesc) 之前剥干净，否则解析直接失败。
        String atInvokeTarget = null;
        String slotOverride = null;
        // 槽位覆盖段：最后一个 | 之后形如 "4=5,2=null"（含 '=' 且不含描述符分号）。
        // 与 @method 格式可组合（如 HANDLER_DESC@method:desc|4=5,5=6）。
        int lastBar = target.lastIndexOf('|');
        if (lastBar >= 0) {
            String tail = target.substring(lastBar + 1).trim();
            if (tail.contains("=") && !tail.contains(";")) {
                slotOverride = tail;
                target = target.substring(0, lastBar).trim();
            }
        }
        if (!target.startsWith("@") && target.contains("|")) {
            int bar = target.indexOf('|');
            if (bar >= 0) {
                String left = target.substring(0, bar).trim();
                if (left.startsWith("INVOKE:")) {
                    atInvokeTarget = left.substring("INVOKE:".length()).trim();
                    target = target.substring(bar + 1).trim();
                }
            }
        }
        String redirectMethod = null;
        String newDesc = target;
        if (target.startsWith("@")) {
            int sep = target.indexOf(':');
            if (sep < 0) {
                return 0;
            }
            redirectMethod = target.substring(1, sep).trim();
            newDesc = target.substring(sep + 1).trim();
        }
        int changed = 0;
        if (atInvokeTarget != null) {
            changed += retargetAtTarget(method, atInvokeTarget);
        }
        if (redirectMethod != null) {
            changed += retargetMethod(method, redirectMethod);
        }
        try {
            Type oldType = Type.getMethodType(method.desc);
            Type newType = Type.getMethodType(newDesc);
            // 返回类型变化允许通过（remap 表条目人工确认语义安全）：典型场景是
            // @Redirect 的回落调用点返回类型放宽（如 CuboidModel -> UnbakedModel，
            // 新类型是旧类型的超类），方法体 ARETURN 栈顶必然通过 JVM 校验。
            // 若误用（新类型不是旧类型超类），verifier 会以 VerifyError 兜底并给出方法名。
            Type[] oldArgs = oldType.getArgumentTypes();
            Type[] newArgs = newType.getArgumentTypes();
            // 非 static handler 的 this 占 slot 0，参数从 1 开始
            boolean isStatic = (method.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
            int base = isStatic ? 0 : 1;
            // 旧参数槽位起始 -> 参数序号
            Map<Integer, Type> oldSlots = new HashMap<>();
            int slot = base;
            for (Type t : oldArgs) {
                oldSlots.put(slot, t);
                slot += t.getSize();
            }
            int oldSlotCount = slot;
            slot = base;
            Map<Integer, Type> newSlots = new HashMap<>();
            for (Type t : newArgs) {
                newSlots.put(slot, t);
                slot += t.getSize();
            }
            int newSlotCount = slot;
            // 同类型按出现顺序配对（如 redirectSleepDirection：BlockState 在旧/新
            // 描述符里各出现两次——instance 与 bedBlockState——按 slot 升序一一对应）。
            // 某类型旧有新无时该参数被删除，映射为 null；方法体若真的访问它，
            // 下面的 VarInsn 扫描会保守放弃。
            Map<String, java.util.ArrayDeque<Integer>> newByType = new HashMap<>();
            for (var ne : newSlots.entrySet()) {
                newByType.computeIfAbsent(ne.getValue().getDescriptor(), k -> new java.util.ArrayDeque<>())
                        .add(ne.getKey());
            }
            // 贪心映射：旧槽位 -> 新槽位；this（非 static）恒等映射
            Map<Integer, Integer> mapping = new HashMap<>();
            if (!isStatic) {
                mapping.put(0, 0);
            }
            List<Integer> oldSlotOrder = new ArrayList<>(oldSlots.keySet());
            oldSlotOrder.sort(Integer::compareTo);
            for (int oldSlot : oldSlotOrder) {
                Type t = oldSlots.get(oldSlot);
                var queue = newByType.get(t.getDescriptor());
                mapping.put(oldSlot, (queue != null && !queue.isEmpty()) ? queue.poll() : null);
            }
            // 槽位映射覆盖：remap 表复合格式第三段（如 "4=5,2=null"），按序配对
            // 无法表达的语义修正在这里显式声明（旧槽位 -> 新槽位；null 表示该参数
            // 是新增的、旧方法体无对应物——注意覆盖后不再触发"被删参数"放弃检查，
            // 因为新参数不是被删参数，只是旧方法体恰好没引用）
            if (slotOverride != null) {
                for (String pair : slotOverride.split(",")) {
                    String[] kv = pair.split("=");
                    if (kv.length != 2) {
                        continue;
                    }
                    int oldSlot = Integer.parseInt(kv[0].trim());
                    String nv = kv[1].trim();
                    if (nv.equals("null")) {
                        mapping.put(oldSlot, null);
                    } else {
                        mapping.put(oldSlot, Integer.parseInt(nv));
                    }
                }
            }
            int delta = newSlotCount - oldSlotCount;
            for (AbstractInsnNode ins = method.instructions.getFirst(); ins != null; ins = ins.getNext()) {
                if (ins instanceof VarInsnNode vn) {
                    int v = vn.var;
                    if (v < oldSlotCount) {
                        Integer mapped = mapping.get(v);
                        if (mapped == null) {
                            // 方法体访问了被删除的参数，保守放弃
                            return changed;
                        }
                        vn.var = mapped;
                    } else if (delta != 0) {
                        vn.var = v + delta;
                    }
                }
            }
            // 参数注解数组必须与新形参个数对齐。
            // MixinExtras 的 SugarInjector.findSugars 是按"形参下标"去读
            // visible/invisibleParameterAnnotations 的；描述符加了形参而数组没跟着
            // 长，就会 IndexOutOfBoundsException（dual86 实测：Index 8 out of bounds
            // for length 8 —— 第 9 个形参上的 @Share 读不到）。
            realignParameterAnnotations(method, oldSlots, newSlots, mapping);
            method.desc = newDesc;
            method.signature = null; // 泛型签名与旧描述符配套，清掉避免校验意外
            // 参数表变长时局部变量槽整体后移，maxLocals 必须同步抬高。
            // 漏掉这一步的后果：方法体里 aload <新槽位> 越界，verifier 报
            // VerifyError 或 Mixin 在写入时被截断（SectionCompilerMixin 5 参重载即此）。
            if (method.maxLocals < newSlotCount) {
                method.maxLocals = newSlotCount;
            }
            // @WrapOperation 的 Operation.call(Object[]) varargs：被拦调用参数表
            // 变长时（如 forAllKeyMappings 2 参→3 参），数组长度与新增元素必须同步扩，
            // 否则 MixinExtras 展开参数时越界
            changed += expandOperationCallArgs(method, oldArgs, newArgs, base);
            return changed + 1;
        } catch (IllegalArgumentException e) {
            return changed;
        }
    }

    /**
     * 把参数注解数组从"旧形参顺序"重排到"新形参顺序"。
     *
     * <p>ASM 的 {@code visibleParameterAnnotations}/{@code invisibleParameterAnnotations}
     * 长度必须等于形参个数，下标即形参序号。改描述符时若不同步，MixinExtras 的
     * {@code SugarInjector.findSugars} 会按新形参个数遍历并越界。
     *
     * <p>映射关系来自 {@code mapping}（旧槽位 -> 新槽位）：旧第 i 个形参落在新槽位
     * s，就在新数组里找到槽位 s 对应的形参下标 j，把旧数组第 i 项搬过去；
     * 新增形参（没有任何旧形参指向它）留 {@code null}。
     */
    @SuppressWarnings("unchecked")
    private static void realignParameterAnnotations(MethodNode method,
                                                    Map<Integer, Type> oldSlots,
                                                    Map<Integer, Type> newSlots,
                                                    Map<Integer, Integer> mapping) {
        List<Integer> oldOrder = new ArrayList<>(oldSlots.keySet());
        oldOrder.sort(Integer::compareTo);
        List<Integer> newOrder = new ArrayList<>(newSlots.keySet());
        newOrder.sort(Integer::compareTo);
        if (oldOrder.size() == newOrder.size()) {
            // 形参个数没变（只是类型/顺序调整）时也要重排，但长度一致可直接走下面的逻辑
        }
        for (int which = 0; which < 2; which++) {
            List<AnnotationNode>[] oldArr = which == 0
                    ? method.visibleParameterAnnotations
                    : method.invisibleParameterAnnotations;
            if (oldArr == null) {
                continue;
            }
            List<AnnotationNode>[] newArr = new List[newOrder.size()];
            boolean any = false;
            for (int i = 0; i < oldOrder.size() && i < oldArr.length; i++) {
                Integer targetSlot = mapping.get(oldOrder.get(i));
                if (targetSlot == null) {
                    continue;
                }
                int j = newOrder.indexOf(targetSlot);
                if (j >= 0 && j < newArr.length) {
                    newArr[j] = oldArr[i];
                    if (oldArr[i] != null) {
                        any = true;
                    }
                }
            }
            // 全为 null 时保持 null 引用，避免 ASM 写出空注解属性
            List<AnnotationNode>[] result = any ? newArr : null;
            if (which == 0) {
                method.visibleParameterAnnotations = result;
            } else {
                method.invisibleParameterAnnotations = result;
            }
        }
    }

    /**
     * 扩 {@code Operation.call(Object[])} 的 varargs 数组：被拦调用参数表变长
     * （opNew &gt; opOld）时，每个 call 点的数组长度常量与新增元素同步扩。
     * 新增元素从新 handler 参数表取（被拦调用的参数原样转发），primitive 需装箱。
     */
    private static int expandOperationCallArgs(MethodNode method, Type[] oldArgs, Type[] newArgs, int base) {
        String OP = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
        int opOld = -1;
        int opNew = -1;
        for (int i = 0; i < oldArgs.length; i++) {
            if (oldArgs[i].getDescriptor().equals(OP)) {
                opOld = i;
            }
        }
        for (int i = 0; i < newArgs.length; i++) {
            if (newArgs[i].getDescriptor().equals(OP)) {
                opNew = i;
            }
        }
        if (opOld < 0 || opNew <= opOld) {
            return 0;
        }
        int changed = 0;
        for (var it = method.instructions.iterator(); it.hasNext(); ) {
            var ins = it.next();
            if (!(ins instanceof org.objectweb.asm.tree.MethodInsnNode mi)
                    || mi.getOpcode() != Opcodes.INVOKEINTERFACE
                    || !"call".equals(mi.name)
                    || !mi.owner.endsWith("Operation")) {
                continue;
            }
            // 回溯该 call 的 ANEWARRAY java/lang/Object（跳过 label/帧；撞到其他
            // 方法调用还没找到就放弃）
            org.objectweb.asm.tree.TypeInsnNode arr = null;
            for (AbstractInsnNode p = ins.getPrevious(); p != null; p = p.getPrevious()) {
                if (p instanceof org.objectweb.asm.tree.MethodInsnNode) {
                    break;
                }
                if (p instanceof org.objectweb.asm.tree.TypeInsnNode ti
                        && ti.getOpcode() == Opcodes.ANEWARRAY
                        && "java/lang/Object".equals(ti.desc)) {
                    arr = ti;
                    break;
                }
            }
            if (arr == null) {
                continue;
            }
            // 数组长度常量（ANEWARRAY 的前一条 int push）
            AbstractInsnNode lenInsn = arr.getPrevious();
            if (lenInsn instanceof org.objectweb.asm.tree.IntInsnNode ii && ii.getOpcode() == Opcodes.BIPUSH) {
                ii.operand = opNew;
            } else if (lenInsn instanceof org.objectweb.asm.tree.InsnNode in
                    && in.getOpcode() >= Opcodes.ICONST_0 && in.getOpcode() <= Opcodes.ICONST_5) {
                method.instructions.set(lenInsn, pushInt(opNew));
            } else {
                continue; // 非常量长度，保守跳过
            }
            // 追加新增元素的 AASTORE（被拦调用参数原样转发，primitive 装箱）
            for (int i = opOld; i < opNew; i++) {
                Type t = newArgs[i];
                int slot = base;
                for (int j = 0; j < i; j++) {
                    slot += newArgs[j].getSize();
                }
                method.instructions.insertBefore(ins, new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                method.instructions.insertBefore(ins, pushInt(i));
                method.instructions.insertBefore(ins, new org.objectweb.asm.tree.VarInsnNode(t.getOpcode(Opcodes.ILOAD), slot));
                String d = t.getDescriptor();
                String box = switch (d) {
                    // boolean 必须装箱成 Boolean。之前这里误写成 Integer.valueOf(boolean)，
                    // 会在 MixinExtras WrapOperation 展开 forAllKeyMappings(Key,Consumer,boolean)
                    // 的第三个参数时生成 NoSuchMethodError: Integer.valueOf(boolean)。
                    case "Z" -> "(Z)Ljava/lang/Boolean;";
                    case "B" -> "(B)Ljava/lang/Integer;";
                    case "S" -> "(S)Ljava/lang/Integer;";
                    case "C" -> "(C)Ljava/lang/Character;";
                    case "I" -> "(I)Ljava/lang/Integer;";
                    case "J" -> "(J)Ljava/lang/Long;";
                    case "F" -> "(F)Ljava/lang/Float;";
                    case "D" -> "(D)Ljava/lang/Double;";
                    default -> null;
                };
                if (box != null) {
                    String owner = switch (d) {
                        case "Z" -> "java/lang/Boolean";
                        case "B", "S", "C", "I" -> "java/lang/Integer";
                        case "J" -> "java/lang/Long";
                        case "F" -> "java/lang/Float";
                        default -> "java/lang/Double";
                    };
                    method.instructions.insertBefore(ins, new org.objectweb.asm.tree.MethodInsnNode(
                            Opcodes.INVOKESTATIC, owner, "valueOf", box, false));
                }
                method.instructions.insertBefore(ins, new org.objectweb.asm.tree.InsnNode(Opcodes.AASTORE));
            }
            changed++;
        }
        return changed;
    }

    private static AbstractInsnNode pushInt(int v) {
        if (v >= 0 && v <= 5) {
            return new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0 + v);
        }
        return new org.objectweb.asm.tree.IntInsnNode(Opcodes.BIPUSH, v);
    }

    /** 改注入注解的 @At 为指定 INVOKE target（HANDLER_DESC 复合格式的左半）。 */
    private static int retargetAtTarget(MethodNode method, String invokeTarget) {        int changed = 0;
        for (var list : new java.util.List<?>[] {method.visibleAnnotations, method.invisibleAnnotations}) {
            if (list == null) {
                continue;
            }
            for (Object item : list) {
                if (!(item instanceof AnnotationNode node) || !ANNOTATIONS_WITH_AT.contains(node.desc)) {
                    continue;
                }
                Object at = get(node, "at");
                java.util.List<?> ats = at instanceof AnnotationNode single
                        ? List.of(single)
                        : (at instanceof List<?> l ? l : List.of());
                for (Object a : ats) {
                    if (a instanceof AnnotationNode single) {
                        set(single, "value", "INVOKE");
                        set(single, "target", invokeTarget);
                        remove(single, "ordinal");
                        remove(single, "slice");
                        changed++;
                    }
                }
            }
        }
        return changed;
    }

    /**
     * 重命名 mixin 的 {@code @Shadow} 字段，并同步方法体引用（owner 为 mixin 类自身、
     * 名字为旧名的 GET/PUTFIELD）。
     *
     * <p>Mixin attach 会把 shadow 字段 renameTo 目标字段名，所以 mixin 侧字段名本身
     * 任意——只要能 attach 成功。@Shadow(alias=...) 的 fallback 在 0.17.5 fork 上
     * 实测不生效，直接改名 + 改引用最可靠。改完后方法体引用由 Mixin 的 shadow 映射
     * 重定向到目标字段（名字与 desc 均一致）。
     */
    private static int renameShadowField(ClassNode classNode, org.objectweb.asm.tree.FieldNode field, String target) {
        if (field.name.equals(target)) {
            return 0;
        }
        String oldName = field.name;
        field.name = target;
        int refs = 0;
        if (classNode.methods != null) {
            for (var method : classNode.methods) {
                if (method.instructions == null) {
                    continue;
                }
                for (var insn : method.instructions) {
                    if (insn instanceof org.objectweb.asm.tree.FieldInsnNode fin
                            && classNode.name.equals(fin.owner) && oldName.equals(fin.name)) {
                        fin.name = target;
                        refs++;
                    }
                }
            }
        }
        return 1 + refs;
    }

    /** DROP 只允许删真正带注入注解的方法，避免误删普通成员。 */
    private static boolean hasInjectionAnnotation(MethodNode method) {
        for (var list : new java.util.List<?>[] {method.visibleAnnotations, method.invisibleAnnotations}) {
            if (list == null) {
                continue;
            }
            for (Object item : list) {
                if (item instanceof AnnotationNode node && ANNOTATIONS_WITH_AT.contains(node.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int applyToMethod(MethodNode method, InjectionRemapTable.Remap remap) {
        int changed = 0;
        if (method.visibleAnnotations != null) {
            for (AnnotationNode annotation : method.visibleAnnotations) {
                changed += applyToAnnotation(annotation, remap);
            }
        }
        if (method.invisibleAnnotations != null) {
            for (AnnotationNode annotation : method.invisibleAnnotations) {
                changed += applyToAnnotation(annotation, remap);
            }
        }
        return changed;
    }

    private static int applyToAnnotation(AnnotationNode annotation, InjectionRemapTable.Remap remap) {
        if (annotation == null || !ANNOTATIONS_WITH_AT.contains(annotation.desc)) {
            return 0;
        }
        if (remap.kind() == InjectionRemapTable.Remap.Kind.INVOKE_SLICE) {
            return applyInvokeWithSlice(annotation, remap.target());
        }
        Object at = get(annotation, "at");
        if (at instanceof AnnotationNode single) {
            return applyToAt(single, remap) ? 1 : 0;
        }
        if (at instanceof List<?> list) {
            int changed = 0;
            for (Object item : list) {
                if (item instanceof AnnotationNode node && applyToAt(node, remap)) {
                    changed++;
                }
            }
            return changed;
        }
        return 0;
    }

    private static boolean applyToAt(AnnotationNode at, InjectionRemapTable.Remap remap) {
        if (at.desc == null || !AT_DESC.equals(at.desc)) {
            return false;
        }
        switch (remap.kind()) {
            case POSITION -> {
                set(at, "value", remap.target());
                remove(at, "target");
                remove(at, "ordinal");
                return true;
            }
            case INVOKE -> {
                set(at, "value", "INVOKE");
                set(at, "target", remap.target());
                remove(at, "ordinal");
                return true;
            }
            case FIELD -> {
                set(at, "value", "FIELD");
                set(at, "target", remap.target());
                remove(at, "ordinal");
                return true;
            }
            case NEW -> {
                set(at, "value", "NEW");
                set(at, "target", remap.target());
                remove(at, "ordinal");
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private static Object get(AnnotationNode node, String key) {
        if (node.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < node.values.size(); i += 2) {
            if (key.equals(node.values.get(i))) {
                return node.values.get(i + 1);
            }
        }
        return null;
    }

    private static void set(AnnotationNode node, String key, Object value) {
        if (node.values == null) {
            node.values = new ArrayList<>();
        }
        for (int i = 0; i + 1 < node.values.size(); i += 2) {
            if (key.equals(node.values.get(i))) {
                node.values.set(i + 1, value);
                return;
            }
        }
        node.values.add(key);
        node.values.add(value);
    }

    private static void remove(AnnotationNode node, String key) {
        if (node.values == null) {
            return;
        }
        for (int i = 0; i + 1 < node.values.size(); i += 2) {
            if (key.equals(node.values.get(i))) {
                node.values.remove(i);
                node.values.remove(i);
                return;
            }
        }
    }
}
