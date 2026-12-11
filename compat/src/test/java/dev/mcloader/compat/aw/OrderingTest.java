package dev.mcloader.compat.aw;

import com.google.common.graph.GraphBuilder;
import dev.mcloader.compat.aw.FabricAccessWidenerProcessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import net.neoforged.fml.loading.toposort.TopologicalSort;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/**
 * 把真实的内置节点声明 + 本模块的 processor 放进同一张图，用真实的
 * {@link TopologicalSort} 与真实的比较器跑一遍，验证叠加顺序。
 *
 * <p>内置节点的 name / runsBefore / runsAfter / orderingHint 抄自 26.3.x 源码：
 * <ul>
 *   <li>{@code AccessTransformerService}</li>
 *   <li>{@code FMLMixinGeneratingClassProcessor}（mixin_frame_context）</li>
 *   <li>{@code FMLMixinClassProcessor}（mixin）</li>
 *   <li>{@code RuntimeEnumExtender}</li>
 *   <li>{@code SimpleProcessorsGroup}</li>
 *   <li>{@code NeoForgeDevDistCleaner}</li>
 * </ul>
 *
 * <p>{@code ClassProcessorSet.Builder.sortProcessors} 是 private，这里按源码逐行复刻（含边构建与比较器），
 * 唯一的差别是不做 crash report 注册。
 */
public final class OrderingTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        var processors = new ArrayList<ClassProcessor>();
        processors.add(new Stub(ClassProcessorIds.DIST_CLEANER, Set.of(ClassProcessorIds.COMPUTING_FRAMES), Set.of(),
                ClassProcessor.OrderingHint.DEFAULT));
        processors.add(new Stub(ClassProcessorIds.ACCESS_TRANSFORMERS, Set.of(ClassProcessorIds.MIXIN_FRAME_CONTEXT), Set.of(),
                ClassProcessor.OrderingHint.DEFAULT));
        // 本模块的真实处理器，空 AW 列表——只验证它声明的边
        processors.add(new FabricAccessWidenerProcessor(List.of()));
        processors.add(new Stub(ClassProcessorIds.MIXIN_FRAME_CONTEXT,
                Set.of(ClassProcessorIds.COMPUTING_FRAMES, ClassProcessorIds.MIXIN), Set.of(),
                ClassProcessor.OrderingHint.LATE));
        processors.add(new Stub(ClassProcessorIds.RUNTIME_ENUM_EXTENDER, Set.of(ClassProcessorIds.MIXIN),
                Set.of(ClassProcessorIds.COMPUTING_FRAMES), ClassProcessor.OrderingHint.EARLY));
        processors.add(new Stub(ClassProcessorIds.MIXIN, Set.of(),
                Set.of(ClassProcessorIds.COMPUTING_FRAMES), ClassProcessor.OrderingHint.EARLY));
        processors.add(new Stub(ClassProcessorIds.SIMPLE_PROCESSORS_GROUP, Set.of(),
                Set.of(ClassProcessorIds.COMPUTING_FRAMES, ClassProcessorIds.MIXIN), ClassProcessor.OrderingHint.DEFAULT));

        var sorted = sort(processors);
        var names = sorted.stream().map(p -> p.name().toString()).toList();
        System.out.println("resolved order:");
        for (var i = 0; i < names.size(); i++) {
            System.out.printf("  %d. %s%n", i + 1, names.get(i));
        }

        // 唯一会静默出错的三条约束
        check("AT before AW", index(names, "neoforge:access_transformer") < index(names, "mcloader:fabric_access_widener"));
        check("AW before mixin_frame_context",
                index(names, "mcloader:fabric_access_widener") < index(names, "neoforge:mixin_frame_context"));
        check("AW before computing_frames",
                index(names, "mcloader:fabric_access_widener") < index(names, "neoforge:computing_frames"));
        check("mixin after computing_frames",
                index(names, "neoforge:computing_frames") < index(names, "neoforge:mixin"));
        check("coremods after mixin",
                index(names, "neoforge:mixin") < index(names, "neoforge:simple_processors_default"));

        // 确定性：两次排序结果一致（Guava 的节点迭代顺序不定，靠比较器收敛）
        check("deterministic", names.equals(sort(processors).stream().map(p -> p.name().toString()).toList()));

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** 复刻 {@code ClassProcessorSet.Builder.sortProcessors}。 */
    private static List<ClassProcessor> sort(List<ClassProcessor> allProcessors) {
        var transformers = new HashMap<ProcessorName, ClassProcessor>();
        var graph = GraphBuilder.directed().<ClassProcessor>build();

        var computingFrames = new Stub(ClassProcessorIds.COMPUTING_FRAMES, Set.of(), Set.of(),
                ClassProcessor.OrderingHint.EARLY);
        graph.addNode(computingFrames);
        transformers.put(computingFrames.name(), computingFrames);

        for (var transformer : allProcessors) {
            if (transformers.containsKey(transformer.name())) {
                throw new IllegalStateException("Duplicate transformers with name: " + transformer.name());
            }
            graph.addNode(transformer);
            transformers.put(transformer.name(), transformer);
        }

        for (var self : transformers.values()) {
            for (var targetName : self.runsBefore()) {
                var target = transformers.get(targetName);
                if (target == self || target == null) {
                    continue;
                }
                graph.putEdge(self, target);
            }
            for (var targetName : self.runsAfter()) {
                var target = transformers.get(targetName);
                if (target == self || target == null) {
                    continue;
                }
                graph.putEdge(target, self);
            }
        }

        return TopologicalSort.topologicalSort(graph,
                Comparator.comparing(ClassProcessor::orderingHint).thenComparing(ClassProcessor::name));
    }

    private static int index(List<String> names, String name) {
        var i = names.indexOf(name);
        if (i < 0) {
            throw new AssertionError("missing " + name + " in " + names);
        }
        return i;
    }

    private record Stub(ProcessorName name, Set<ProcessorName> runsBefore, Set<ProcessorName> runsAfter,
            ClassProcessor.OrderingHint orderingHint) implements ClassProcessor {
        @Override
        public boolean handlesClass(SelectionContext context) {
            return false;
        }

        @Override
        public ComputeFlags processClass(TransformationContext context) {
            return ComputeFlags.NO_REWRITE;
        }
    }

    private static void check(String what, boolean condition) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL  " + what);
        }
    }
}
