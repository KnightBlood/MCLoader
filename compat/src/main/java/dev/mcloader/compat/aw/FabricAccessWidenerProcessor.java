package dev.mcloader.compat.aw;

import java.util.List;
import java.util.Set;
import net.neoforged.neoforgespi.transformation.BytecodeProvider;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/**
 * 把 Fabric 的 Access Widener 插进 NeoForge 的 {@code ClassProcessor} 图。
 *
 * <h2>为什么是这两个约束</h2>
 * <ul>
 *   <li>{@code runsAfter(ACCESS_TRANSFORMERS)} —— AT 先落，AW 只做增量。两者都只改访问位，
 *       交换顺序结果相同，但固定顺序才能让「谁放宽了什么」在审计日志里可复现。</li>
 *   <li>{@code runsBefore(MIXIN_FRAME_CONTEXT)} —— 和 {@code AccessTransformerService} 完全相同的理由：
 *       mixin 在捕获阶段就把目标类的 {@code ClassInfo} 定型了，{@code @Shadow} / {@code @Accessor}
 *       的合法性校验基于那份快照。AW 跑晚了，快照里字段还是 private，mixin 直接拒绝应用，
 *       而报错信息会指向 mixin，不指向这里 —— 这是整个共存方案里最难查的一类问题。</li>
 * </ul>
 *
 * <p>刻意**不**声明 {@code runsAfter(COMPUTING_FRAMES)}：本处理器只改访问位，
 * 一律返回 {@code SIMPLE_REWRITE}。一旦返回 {@code COMPUTE_FRAMES}，
 * {@code ClassTransformer} 会抛 {@code IllegalStateException}（canRecomputeFrames 检查）。
 */
public final class FabricAccessWidenerProcessor implements ClassProcessor {

    public static final ProcessorName NAME = new ProcessorName("mcloader", "fabric_access_widener");

    /**
     * 在 {@link #link} 之前被调用时没有任何字节码来源，transitive 条目会全部失效
     * （但直接条目照常生效），所以这里给一个会抛异常的兜底，而不是 null。
     */
    private volatile BytecodeProvider bytecodeProvider = name -> {
        throw new ClassNotFoundException(name);
    };

    private final FabricAccessWidenerEngine engine;

    public FabricAccessWidenerProcessor(List<AccessWidenerFile> files) {
        this.engine = FabricAccessWidenerEngine.create(
                internalName -> bytecodeProvider.getByteCode(internalName.replace('/', '.')),
                files);
    }

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.ACCESS_TRANSFORMERS);
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.MIXIN_FRAME_CONTEXT);
    }

    @Override
    public void link(LinkContext context) {
        this.bytecodeProvider = context.bytecodeProvider();
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        return !context.empty() && engine.handles(context.type());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        var changed = engine.transform(
                context.node(),
                context.type(),
                activity -> context.audit("fabric_access_widener", activity));
        return changed ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
    }

    /** 命名空间不兼容（intermediary）而被拒绝的文件，上层应把它变成一条 mod 加载错误。 */
    public List<AccessWidenerFile> rejectedFiles() {
        return engine.rejectedFiles();
    }

    public int entryCount() {
        return engine.entryCount();
    }
}
