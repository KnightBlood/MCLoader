package dev.mcloader.compat.aw;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 把 AW 条目施加到 {@link ClassNode} 上。
 *
 * <p>这个类只做「访问位修改」，永远不返回 {@code COMPUTE_FRAMES}：改 ACC_PUBLIC / ACC_FINAL
 * 不会影响 maxs 与 StackMapTable，所以调用方一律用 {@code SIMPLE_REWRITE}。
 *
 * <h2>transitive 的处理</h2>
 * AT 没有 transitive 概念，AW 有。{@code transitive-accessible class X} 的语义是
 * 「X 以及所有子类型都放宽」。运行时无法枚举子类，所以只能在每个类加载时**反查**：
 * 沿 superName / interfaces 向上走，看是否到达某个 transitive owner。
 *
 * <p>代价：只要存在 transitive 条目，{@link #handles(Type)} 对每个类都要走一次层次。
 * 因此做了两级缓存（直接父节点、祖先集合），并且只在 transitive 条目非空时才启用。
 * 没有 transitive 条目的 mod（绝大多数）走的是纯 {@code HashMap} 命中路径，没有额外开销。
 *
 * <p>重入：{@code hierarchy.bytecode()} 在变换过程中请求另一个类，会触发那个类也走一遍管线。
 * FML 的 {@code ClassTransformer} 用 {@code upToTransformer} 支持这种嵌套（mixin 正是这么用的），
 * 这里再加 {@link #MAX_DEPTH} 与 visited 集合兜底，防止病态继承链把栈打穿。
 */
public final class FabricAccessWidenerEngine {

    private static final int MAX_DEPTH = 64;

    private final ClassHierarchySource hierarchy;

    /** owner 内部名 -> 该类的全部条目（含 transitive 的，owner 自己也要生效） */
    private final Map<String, List<AccessWidenerEntry>> byOwner = new HashMap<>();
    private final List<AccessWidenerEntry> transitiveEntries = new ArrayList<>();
    private final Set<String> transitiveOwners = new HashSet<>();
    private final List<AccessWidenerFile> rejected = new ArrayList<>();

    // 26.3 的 registry 解码会在 ForkJoinPool 里并行加载类；层次缓存必须线程安全。
    // 而且不能用 ConcurrentHashMap.computeIfAbsent —— 回调里又会请求其他类的层次，属于递归更新。
    private final Map<String, String[]> parentsCache = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> ancestorsCache = new ConcurrentHashMap<>();

    private FabricAccessWidenerEngine(ClassHierarchySource hierarchy) {
        this.hierarchy = hierarchy;
    }

    public static FabricAccessWidenerEngine create(ClassHierarchySource hierarchy, List<AccessWidenerFile> files) {
        var engine = new FabricAccessWidenerEngine(hierarchy);
        for (var file : files) {
            if (!file.isNamespaceCompatible()) {
                // intermediary 目标 = 1.21.x 及更早编译的 mod，目标名与 26.3 对不上。
                // 在这里拒绝，让上层把它变成一条明确的 mod 加载错误，而不是运行期 NoSuchFieldError。
                engine.rejected.add(file);
                continue;
            }
            for (var entry : file.entries()) {
                engine.byOwner.computeIfAbsent(entry.owner(), k -> new ArrayList<>()).add(entry);
                if (entry.transitive()) {
                    engine.transitiveEntries.add(entry);
                    engine.transitiveOwners.add(entry.owner());
                }
            }
        }
        return engine;
    }

    public boolean isEmpty() {
        return byOwner.isEmpty();
    }

    public List<AccessWidenerFile> rejectedFiles() {
        return List.copyOf(rejected);
    }

    public int entryCount() {
        return byOwner.values().stream().mapToInt(List::size).sum();
    }

    // ---------------------------------------------------------------- 选择

    /** 供 {@code handlesClass} 使用：这个类有没有可能需要改。 */
    public boolean handles(Type type) {
        var name = type.getInternalName();
        if (byOwner.containsKey(name)) {
            return true;
        }
        if (transitiveOwners.isEmpty()) {
            return false;
        }
        return !applicableTransitive(name).isEmpty();
    }

    private List<AccessWidenerEntry> applicableEntries(String name) {
        var direct = byOwner.get(name);
        var inherited = applicableTransitive(name);
        if (direct == null && inherited.isEmpty()) {
            return List.of();
        }
        var out = new LinkedHashSet<AccessWidenerEntry>();
        if (direct != null) {
            out.addAll(direct);
        }
        out.addAll(inherited);
        return new ArrayList<>(out);
    }

    private List<AccessWidenerEntry> applicableTransitive(String name) {
        if (transitiveOwners.isEmpty()) {
            return List.of();
        }
        var ancestors = ancestorsOf(name);
        if (ancestors.isEmpty()) {
            return List.of();
        }
        var out = new ArrayList<AccessWidenerEntry>();
        for (var entry : transitiveEntries) {
            if (ancestors.contains(entry.owner())) {
                out.add(entry);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 施加

    /** @return 是否真的改动了字节码 */
    public boolean transform(ClassNode node, Type type, Consumer<String> audit) {
        var entries = applicableEntries(type.getInternalName());
        if (entries.isEmpty()) {
            return false;
        }

        var changed = false;
        for (var entry : entries) {
            switch (entry.kind()) {
                case CLASS -> changed |= applyToClass(node, entry, audit);
                case METHOD -> {
                    for (var method : node.methods) {
                        if (method.name.equals(entry.name()) && method.desc.equals(entry.descriptor())) {
                            changed |= applyToMethod(method, entry, audit);
                        }
                    }
                }
                case FIELD -> {
                    for (var field : node.fields) {
                        if (field.name.equals(entry.name()) && field.desc.equals(entry.descriptor())) {
                            changed |= applyToField(field, entry, audit);
                        }
                    }
                }
                case INTERFACE -> changed |= injectInterface(node, entry, audit);
            }
        }
        return changed;
    }

    private static boolean injectInterface(ClassNode node, AccessWidenerEntry entry, Consumer<String> audit) {
        if (node.interfaces.contains(entry.name())) {
            return false;
        }
        node.interfaces.add(entry.name());
        return report(true, entry, audit);
    }

    private static boolean applyToClass(ClassNode node, AccessWidenerEntry entry, Consumer<String> audit) {
        var before = node.access;
        switch (entry.access()) {
            case ACCESSIBLE -> node.access = makePublic(node.access);
            case EXTENDABLE -> node.access = makePublic(node.access) & ~Opcodes.ACC_FINAL;
            case MUTABLE -> {
                return false; // 解析阶段已拒绝，这里只是让 switch 完备
            }
        }
        return report(before != node.access, entry, audit);
    }

    private static boolean applyToMethod(MethodNode node, AccessWidenerEntry entry, Consumer<String> audit) {
        var before = node.access;
        switch (entry.access()) {
            case ACCESSIBLE -> node.access = makePublic(node.access);
            case EXTENDABLE -> {
                var access = node.access & ~Opcodes.ACC_FINAL;
                // 已经是 public 就不要降级成 protected
                if ((access & Opcodes.ACC_PUBLIC) == 0) {
                    access = (access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PROTECTED;
                }
                node.access = access;
            }
            case MUTABLE -> {
                return false;
            }
        }
        return report(before != node.access, entry, audit);
    }

    private static boolean applyToField(FieldNode node, AccessWidenerEntry entry, Consumer<String> audit) {
        var before = node.access;
        switch (entry.access()) {
            case ACCESSIBLE -> node.access = makePublic(node.access);
            case MUTABLE -> node.access = node.access & ~Opcodes.ACC_FINAL;
            case EXTENDABLE -> {
                return false;
            }
        }
        return report(before != node.access, entry, audit);
    }

    private static boolean report(boolean changed, AccessWidenerEntry entry, Consumer<String> audit) {
        if (changed && audit != null) {
            audit.accept(entry.display());
        }
        return changed;
    }

    private static int makePublic(int access) {
        return (access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
    }

    // ---------------------------------------------------------------- 层次

    private Set<String> ancestorsOf(String name) {
        var cached = ancestorsCache.get(name);
        if (cached != null) {
            return cached;
        }
        var computed = computeAncestors(name);
        ancestorsCache.put(name, computed);
        return computed;
    }

    private Set<String> computeAncestors(String name) {
        var out = new LinkedHashSet<String>();
        var queue = new ArrayDeque<String>();
        pushParents(name, queue);

        var visited = new HashSet<String>();
        visited.add(name);

        while (!queue.isEmpty() && visited.size() < MAX_DEPTH) {
            var current = queue.poll();
            if (current == null || !visited.add(current)) {
                continue;
            }
            out.add(current);
            pushParents(current, queue);
        }
        return out;
    }

    private void pushParents(String name, ArrayDeque<String> queue) {
        for (var parent : parentsOf(name)) {
            if (parent != null && !parent.isEmpty()) {
                queue.add(parent);
            }
        }
    }

    private String[] parentsOf(String internalName) {
        var cached = parentsCache.get(internalName);
        if (cached != null) {
            return cached;
        }
        String[] out;
        try {
            var bytes = hierarchy.bytecode(internalName);
            if (bytes == null) {
                out = new String[0];
            } else {
                // 只读头部，不解析整个类
                var reader = new ClassReader(bytes);
                var superName = reader.getSuperName();
                var interfaces = reader.getInterfaces();
                out = new String[interfaces.length + 1];
                out[0] = superName;
                System.arraycopy(interfaces, 0, out, 1, interfaces.length);
            }
        } catch (ClassNotFoundException | RuntimeException e) {
            out = new String[0];
        }
        parentsCache.put(internalName, out);
        return out;
    }
}
