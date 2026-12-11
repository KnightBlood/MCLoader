# NeoForge 26.3 × Fabric 共存：字节码叠加顺序梳理

> 结论基于实际拉取的源码，不是推测。仓库与提交见文末「附录 A」。

---

## 0. 先校正前提

你的判断基本成立，但有一处措辞需要收紧：

- **成立**：AT 和 Mixin 不互斥。在 NeoForge 26.3 里，二者根本不是"两套补丁机制"，而是**同一张 `ClassProcessor` 有向图里的两个节点**，由 `runsBefore()` / `runsAfter()` 显式声明先后。`AccessTransformerService` 源码里写着一行注释：
  `// Mixins must see changes to access modifiers in their ClassInfo, or will have issues applying`
  这就是官方承认并已经处理掉的耦合点。
- **成立**：NeoForge 的类加载器原生支持 Mixin。`net.neoforged.fml.loading.mixin` 下有完整的 `IMixinService` 实现（`FMLMixinService`）、`IMixinTransformer` 包装、以及一个专门的 `ClassProcessor`（`FMLMixinClassProcessor`）。依赖版本 `mixin_version=0.17.5+mixin.0.8.7`，与 Fabric Loader 当前使用的**完全同一份 Mixin**。
- **需要收紧**："在同一个 JVM 类加载链中并行工作" —— 准确说是**串行叠加**，不是并行。每个类只有一个 `ClassNode`，处理器按拓扑序依次改它。顺序错了不是"冲突报错"，而是静默产出错误字节码（典型症状：`@Shadow` 找不到字段、`VerifyError`、`NoSuchFieldError`）。
- **不存在**："两套 AT 引擎各改各的"。访问标志修改必须收敛到一条时间线上，否则谁后跑谁赢，结果不可复现。

---

## 1. NeoForge 26.3 的管线到底长什么样

### 1.1 排序算法（决定一切的地方）

`net/neoforged/fml/classloading/transformation/ClassProcessorSet.java`

```java
var graph = GraphBuilder.directed().<ClassProcessor>build();
// 每个处理器的 runsBefore / runsAfter 变成有向边；目标不存在则忽略该边
var sorted = TopologicalSort.topologicalSort(
        graph,
        Comparator.comparing(ClassProcessor::orderingHint).thenComparing(ClassProcessor::name));
```

- 图是 Guava `MutableGraph`，边 = 顺序约束。
- `TopologicalSort` 是 Kahn 算法 + `PriorityQueue`，次要排序键 = `(orderingHint, name)`。
- `orderingHint` 只有 `EARLY / DEFAULT / LATE` 三档，官方注释明说它是"comparatively weak hint"，**边优先**。
- 目标节点不存在时边被丢弃 —— 这是为了允许"可选处理器"（比如 dev-only 的 dist cleaner 不在生产环境时，约束不成立也不报错）。

### 1.2 执行（单 ClassNode 串行改写）

`ClassTransformer.transform()`：

```java
var flags = ComputeFlags.NO_REWRITE;
for (var transformer : transformersToUse) {
    if (COMPUTING_FRAMES.equals(transformer.name())) { allowsComputeFrames = true; continue; }
    var newFlags = transformer.processClass(context);   // 同一个 clazz 被反复改写
    flags = flags.max(newFlags);
    if (flags.ordinal() >= COMPUTE_FRAMES.ordinal()) {
        if (!processors.canRecomputeFrames(transformer.name())) throw new IllegalStateException(...);
        if (!allowsComputeFrames) throw new IllegalStateException(...);
    }
}
```

两个硬规则：

1. 返回 `COMPUTE_FRAMES` 的处理器**必须**在图上是 `COMPUTING_FRAMES` 的后继（直接或间接），否则直接抛 `IllegalStateException`。这是编译期（准确说是链接期）强制的，不是约定。
2. `COMPUTING_FRAMES` 本身是个**空节点/标记**，`processClass` 返回 `NO_REWRITE`，唯一作用是"闸门"：它之前的处理器提供信息（类层次、访问标志），它之后的处理器可以安全地重算栈帧。

### 1.3 内置节点的完整边表

| 处理器 (`ProcessorName`) | runsBefore | runsAfter | orderingHint | 作用 |
|---|---|---|---|---|
| `neoforge:neoforge_dev_dist_cleaner` | `computing_frames` | `{}` | DEFAULT | dev 环境拦截本侧不存在的类 |
| `neoforge:access_transformer` | `mixin_frame_context` | `{}` | DEFAULT | AT 改访问标志 |
| `neoforge:mixin_frame_context` | `computing_frames`, `mixin` | `{}` | LATE | 捕获 mixin 的 `ClassInfo`/类层次，供后续帧计算；同时是 mixin 反查字节码的捕获点 |
| `neoforge:computing_frames` | — | `{}` | EARLY | 空标记，帧重算闸门 |
| `neoforge:runtime_enum_extender` | `mixin` | 默认(`computing_frames`) | EARLY | 扩展枚举；注释写明"要在 mixin 之前，使 mixin 无法把新类变成可扩展" |
| `neoforge:mixin` | `{}` | 默认(`computing_frames`) | EARLY | 真正跑 `IMixinTransformer.transformClass` |
| `neoforge:simple_processors_default` | — | `computing_frames`, `mixin` | DEFAULT | coremod 的 `SimpleClassProcessor` 等归到这组，**在 mixin 之后** |

拓扑结果（**实测**，见附录 C；不是按直觉排的）：

```
ACCESS_TRANSFORMERS → DIST_CLEANER → MIXIN_FRAME_CONTEXT → COMPUTING_FRAMES
                    → RUNTIME_ENUM_EXTENDER → MIXIN → SIMPLE_PROCESSORS_GROUP
```

`DIST_CLEANER` 只有一条边"早于 computing_frames"，没有更紧的约束，所以被次要键 `(orderingHint, name)` 排到了 AT 之后；它实际落在哪一层对语义没有影响（dev-only 的拦截，任何时刻都行，只要早于闸门）。

注意 `MIXIN_FRAME_CONTEXT` 对 `MIXIN` 是 `runsBefore`，即"先捕获、后施加"。这个拆分是整个设计的关键：mixin 需要两层信息，一层是"我要改的类的原始结构"（捕获点，早），一层是"改完之后的方法体"（真正变换，晚，且允许重算帧）。

### 1.4 递归取字节码：`upToTransformer`

```java
public byte[] transform(byte[] inputClass, String className, ProcessorName upToTransformer, ...)
```

当 mixin 需要读另一个类的字节码（`BytecodeProvider`）时，会以 `upToTransformer = MIXIN` 重跑那条链：**AT 已生效、mixin 未生效**。这正好是 mixin 需要的视图，也说明 AT 必须在捕获点之前，否则被反查的类访问标志是旧的。

---

## 2. Fabric 侧的等价顺序

`KnotClassDelegate.getPostMixinClassByteArray()`：

```java
byte[] transformedClassArray = getPreMixinClassByteArray(name, allowFromParent);
...
return getMixinTransformer().transformClassBytes(name, name, transformedClassArray);
```

`getPreMixinClassByteArray()` → `FabricTransformer.transform(isDevelopment, envType, name, input)`，其内部按 visitor 链顺序叠加：

1. `ClassTweaker`（**Access Widener 的实际执行者**）
2. `PackageAccessFixer`（dev-only，包访问放宽）
3. `EnvironmentStrippingData` / `ClassStripper`（`@Environment` 剥离）

所以 Fabric 的等价管线是：

```
AccessWidener → PackageAccessFixer(dev) → EnvStrip → Mixin
```

把两边对齐后可以看出一件事：**Fabric 的 AW 和 NeoForge 的 AT 是同一层的同位素**，都必须落在 mixin 之前。你只提了 AT 和 Mixin，但真正要接的是三方：AT、AW、Mixin。

---

## 3. 合并后的规范叠加顺序

```
 ┌─ discovery 阶段（不在字节码链上）────────────────────────────┐
 │  mod 元数据解析 → AT 文件收集 / AW 文件收集 → Mixin 配置注册  │
 └──────────────────────────────────────────────────────────────┘
                              ↓ link()
 ① ACCESS_TRANSFORMERS     NeoForge AT
 ② fabric:access_widener   ★ 新增：Fabric AW → 语义翻译成 AT 等价的访问位修改
 ③ DIST_CLEANER            (dev only；位置由次要键决定，语义无要求)
 ④ MIXIN_FRAME_CONTEXT     mixin ClassInfo / 类层次捕获
 ⑤ COMPUTING_FRAMES        ── 闸门：此后允许 COMPUTE_FRAMES ──
 ⑥ RUNTIME_ENUM_EXTENDER
 ⑦ MIXIN                   真正的 mixin 变换（AT/AW 结果已可见）
 ⑧ SIMPLE_PROCESSORS_GROUP coremod / 其它 mod 的字节码补丁
```

以上为 `compat/src/test/java/.../OrderingTest.java` 用**真实的** `TopologicalSort`、真实比较器、真实内置节点声明跑出来的结果，不是手工推断。真正有语义意义的只有三条不等式：

```
access_transformer < fabric_access_widener < mixin_frame_context < computing_frames < mixin
```

`DIST_CLEANER` 插进②和④之间只是比较器的产物。

插入点只有两个，且都是**加法**，不需要改 NeoForge 任何一行代码：

### 3.1 `fabric:access_widener` —— 一个 `ClassProcessor`

约束推导：必须在 `ACCESS_TRANSFORMERS` 之后（保证 AT 先落，AW 只做增量、幂等）、必须在 `MIXIN_FRAME_CONTEXT` 之前（否则 mixin 看到旧访问标志）。**不能**声明 `runsAfter(COMPUTING_FRAMES)`，因为它只做 `SIMPLE_REWRITE`，不需要也不允许重算帧。

```java
package com.example.dualloader.compat;

import java.util.Set;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Type;

public final class FabricAccessWidenerProcessor implements ClassProcessor {
    public static final ProcessorName NAME = new ProcessorName("dualloader", "fabric_access_widener");

    private final FabricAccessWidenerEngine engine; // AW 解析结果，按 internal name 建索引

    public FabricAccessWidenerProcessor(FabricAccessWidenerEngine engine) {
        this.engine = engine;
    }

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        // AT 先落，AW 只补增量；二者都只改访问位，交换顺序结果相同，但固定顺序保证可复现
        return Set.of(ClassProcessorIds.ACCESS_TRANSFORMERS);
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        // 与 AccessTransformerService 完全相同的理由：mixin 的 ClassInfo 必须看到放宽后的访问位
        return Set.of(ClassProcessorIds.MIXIN_FRAME_CONTEXT);
    }

    @Override
    public OrderingHint orderingHint() {
        return OrderingHint.DEFAULT;
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        return !context.empty() && engine.hasTargets(context.type());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        // 只改 ACC_PUBLIC / ACC_FINAL 等访问位，方法体与栈帧不变
        return engine.apply(context.node(), context.type())
                ? ComputeFlags.SIMPLE_REWRITE
                : ComputeFlags.NO_REWRITE;
    }
}
```

注册（ServiceLoader，路径必须完全一致）：

```
src/main/resources/META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider
```

```java
public final class DualLoaderProcessorProvider implements ClassProcessorProvider {
    @Override
    public void createProcessors(Context context, Collector collector) {
        var engine = FabricAccessWidenerEngine.loadFromDiscoveredMods();
        if (!engine.isEmpty()) {
            collector.add(new FabricAccessWidenerProcessor(engine));
        }
    }
}
```

> 也可以用 `ClassProcessor` 直接 ServiceLoader 注册（接口注释说明支持），但 `ClassProcessorProvider` 能拿到启动上下文，便于"没有 Fabric mod 时完全不注册节点"，避免污染 AT-only 场景的管线。

### 3.2 AW → 访问位的语义映射

| AW 指令 | 等价操作 | 备注 |
|---|---|---|
| `accessible class/method/field` | 置 `ACC_PUBLIC` | 与 AT 的 `public` 等价 |
| `extendable class` | 清 `ACC_FINAL` + 置 `ACC_PUBLIC` | 与 AT 的 `public-f` 等价 |
| `extendable method` | 清 `ACC_FINAL` + 置 `ACC_PROTECTED` | AT 无直接对应，需要自己处理 |
| `mutable field` | 清 `ACC_FINAL` | AT 的 `public-f` 也能达到，但语义不同 |
| `transitive-*` | **无 AT 对应** | 需要自己沿继承链传播，是唯一需要写逻辑的部分 |

`transitive` 是 AW 独有的：它要求把放宽传播到所有子类。AT 没这个概念，所以这一段必须在 `link()` 阶段先用 `BytecodeProvider` 把类层次算出来（`LinkContext.bytecodeProvider` 正是为此存在），或者放到 `MIXIN_FRAME_CONTEXT` 之后单独一个节点做。**推荐前者**：`link()` 只跑一次，`processClass` 是每类一次的热路径。

### 3.3 Mixin 配置桥 —— 不在字节码链上

这是最容易踩坑、也最容易被误判成"顺序问题"的地方。

NeoForge 的 mixin 配置来源是 `neoforge.mods.toml` 的 `[[mixins]]` 块：

```java
// ModFileParser.getMixinConfigs()
var mixinsEntries = config.getConfigList("mixins");
```

然后 `MixinFacade.addMixins()` 把它塞进 `FMLMixinService`：

```java
service.addMixinConfigContent(mixinConfig.config(), configContent);
Mixins.addConfiguration(mixinConfig.config());
```

Fabric mod 的配置写在 `fabric.mod.json` 的 `"mixins": [...]`（字符串条目 = universal，对象条目可带 `config` / `environment`），所以需要一层 bridge 把条目按同样的方式注册进去。

**实测时序**（`FMLLoader` 源码行号）：

```
375  var mixinFacade = new MixinFacade();        // 设 mixin.service，MixinBootstrap.init() → Phase.PREINIT
395  createClassProcessorSet(...)                // ← ClassProcessorProvider.createProcessors() 在这里
404  buildTransformingLoader(...)                 // TCL 此时才成为上下文类加载器
414  mixinFacade.finishInitialization(...)       // addMixins() → gotoPhase(INIT) → gotoPhase(DEFAULT)
```

所以**注册窗口是 PREINIT 期间、`gotoPhase(INIT)` 之前**，不是"PREINIT 之前"。挂在 `ClassProcessorProvider.createProcessors()` 正好落在这个窗口里。

另一个坑：`finishInitialization` 的注释明确写着 Mixin 通过 TCL 找配置，过早注册会失败。但 `FMLMixinService.getResourceAsStream()` 会**先查** `mixinConfigContents` 映射，所以只要先 `addMixinConfigContent(name, bytes)`（把内容直接交给它），再 `Mixins.addConfiguration(name)`，就不需要 TCL 已经切好。

顺带一个好消息：`MixinFacade` 里已经在用 Fabric 的兼容协议常量 —— `FabricUtil.KEY_MOD_ID`、`FabricUtil.KEY_COMPATIBILITY`、`FabricUtil.COMPATIBILITY_0_17_1`。也就是说 NeoForge 的 mixin 层**本来就是照着 Fabric 的兼容规则写的**，桥接层不需要重新发明行为版本协商。

---

## 4. 三条硬约束（违反就炸）

### 4.1 全进程只能有一个 `org.spongepowered.asm`

`MixinBootstrap` 是全局静态状态，`MixinEnvironment` 是单例。NeoForge 已经把它作为 `FMLMixinService` 装进 `ModLauncher` 的 `TransformingClassLoader`。如果再让 Fabric 的 `Knot` 起来跑一遍 `MixinServiceKnot`，结果是两个 transformer 各自维护 `ClassInfo` 缓存、各自算一次帧，症状是随机的 `VerifyError` 和"mixin 应用了两次"。

**做法**：完全不启动 Fabric 的 launcher。Fabric mod 的字节码补丁**只**通过 `fabric.mod.json` 元数据进入 NeoForge 的 mixin 服务。版本必须锁死在 `0.17.5+mixin.0.8.7`（两边 gradle.properties 里是同一个值），跨小版本就可能触发 `MixinService` 接口不兼容。

### 4.2 访问标志修改必须在 `MIXIN_FRAME_CONTEXT` 之前

这是 AT 源码里那行注释的直译，也是唯一会"静默出错"的点：mixin 在捕获阶段就把目标类的 `ClassInfo` 定型了，`@Shadow` / `@Accessor` / `@Invoker` 的合法性校验基于那份快照。AT/AW 跑晚了，快照里字段还是 `private`，mixin 直接拒绝应用。

### 4.3 `COMPUTE_FRAMES` 的归属

只有 `MIXIN` 和它之后的节点可以返回 `COMPUTE_FRAMES`。AT/AW 一律 `SIMPLE_REWRITE`。这不是性能偏好，是 `ClassTransformer` 里的 `canRecomputeFrames` 检查，写错会抛 `IllegalStateException: Transformer ... requested COMPUTE_FRAMES but is not allowed to do so`。

---

## 5. 26.3 特有的红利：命名空间统一

Mojang 已从 Java Edition 移除混淆（2025-10 公告，1.21.9 起生效），26.3 的官方 jar 是**未混淆**的。可验证的两条证据：

- NeoForge 自己的 `neoforge.mixins.json` **没有 `refmap` 字段**（只有 `required` / `package` / `mixins` / `injectors` / `minVersion`）。
- Fabric Loader 的 `MappingConfiguration.computeRuntimeNamespace()` 默认返回 `OFFICIAL_NAMESPACE`；`getDefaultModDistributionNamespace()` 在 runtime 已是 official 时不再回落到 `intermediary`。

结论：**26.x 的 Fabric mod 与 NeoForge mod 目标名一致**，AT/AW 的 target 和 mixin 的 target 可以 1:1 对应，不需要运行时 remapper、不需要 refmap 重映射。这是相对 1.20 时代（Sinytra Connector 必须内置 RuntimeRemapper）最大的简化。

代价：1.21.x 及更早的 Fabric mod（编译目标是 intermediary）**无法**直接复用，因为它们引用的是 `net/minecraft/class_xxxx`。这条线只能靠版本门槛挡掉，不要在字节码层做补救。

---

## 6. 双方改同一个方法时的语义顺序

这是"叠加"最实际的后果，写进文档避免以后扯皮：

| 场景 | 谁先 | 结果 |
|---|---|---|
| mixin `@Inject` + coremod 改同一方法 | mixin 先（⑦ < ⑧） | coremod 看到的是**已注入**的方法体，其 `MethodNode` 里已经含 mixin 生成的指令 |
| 两个 mixin 改同一方法 | 按 config 注册顺序 | Mixin 框架自身按 priority 排，与 FML 图无关 |
| AT 放宽 + mixin `@Shadow` | AT 先 | 正常 |
| AW 放宽 + mixin `@Shadow` | AW 先（③ < ④） | 正常 |
| AT 与 AW 改同一字段 | AT 先 | 幂等，结果相同 |

推论：**coremod 的 `SimpleClassProcessor` 不能假设自己看到的是原始字节码**。如果某个 coremod 依赖"原始方法体"，它必须显式声明 `runsBefore(MIXIN)`，代价是它看不到 mixin 的结果 —— 二者不可兼得。

---

## 7. 验证顺序是否真的生效

1. **崩溃报告**：`ClassProcessorSet` 构造函数里注册了 `CrashReportCallables.registerCrashCallable("Class Processors", ...)`，走 `ClassTransformStatistics.computeCrashReportEntry`。任何一次崩溃的 `crash-report.txt` 里都能看到每个处理器的 `askedForTransform` / `transforms` 计数 —— 如果 `fabric_access_widener` 的 transforms 是 0，说明 `handlesClass` 的索引建错了。
2. **审计日志**：`ClassProcessorAuditLog` / `ClassProcessorAuditSource`，`TransformationContext.audit(activity, context...)` 是给每个处理器留痕的入口。
3. **类转储**：`-Dfml.classDump` 之类的 TRACE 开关会走 `ClassTransformer.dumpClass()`，把变换后的 class 写到临时目录，直接 `javap` 对比访问位。

---

## 附录 A：拉取的源码

| 目录 | 仓库 | 分支 | 提交 |
|---|---|---|---|
| `vendor/neoforge` | neoforged/NeoForge | `26.3.x` | `4dfee60` |
| `vendor/fml` | neoforged/FancyModLoader | `12.x` | `3e56443` |
| `vendor/modlauncher` | MinecraftForge/ModLauncher | `master` | `b5f35aa` |
| `vendor/fabric-loader` | FabricMC/fabric-loader | `master` | `cb9523b` |
| `vendor/mixin` | SpongePowered/Mixin | `0.8.7` | `4053421` |

关键版本（`neoforge/gradle.properties`、`fml/gradle.properties`）：

```
minecraft_version = 26.3
java_version      = 25
asm_version       = 9.11
accesstransformers_version = 11.0.2
mixin_version     = 0.17.5+mixin.0.8.7   # 与 fabric-loader 同值
fancy_mod_loader_version   = 12.0.17
```

## 附录 B：关键源码位置

| 主题 | 文件 |
|---|---|
| 拓扑排序 + 边构建 | `fml/loader/.../classloading/transformation/ClassProcessorSet.java` |
| 单类串行执行 + 帧闸门 | `fml/loader/.../classloading/transformation/ClassTransformer.java` |
| AT 节点与排序声明 | `fml/loader/.../common/asm/AccessTransformerService.java` |
| Mixin 节点 | `fml/loader/.../loading/mixin/FMLMixinClassProcessor.java` |
| Mixin 捕获点 | `fml/loader/.../loading/mixin/FMLMixinGeneratingClassProcessor.java` |
| Mixin 服务实现 | `fml/loader/.../loading/mixin/FMLMixinService.java` |
| 配置装配 | `fml/loader/.../loading/mixin/MixinFacade.java` |
| 处理器 SPI | `fml/loader/.../neoforgespi/transformation/ClassProcessor.java` |
| Fabric AW 执行 | `fabric-loader/.../impl/transformer/FabricTransformer.java` |
| Fabric 变换入口 | `fabric-loader/.../impl/launch/knot/KnotClassDelegate.java` |
| Fabric 命名空间 | `fabric-loader/.../impl/launch/MappingConfiguration.java` |

## 附录 C：可编译模块 `compat/`

已把 `fabric:access_widener` 和 §3.3 的 Mixin 配置桥都实现为独立模块，并对着 **vendor 里未修改的真实 SPI 源码 / 真实 Mixin 库** 编译、跑测。

```
compat/
├── build.sh                                   # 编译 + 三个测试，无 Gradle 依赖
├── lib/                                        # asm / asm-tree / annotations / slf4j / guava / jspecify / gson / sponge-mixin
├── src/main/java/dev/mcloader/compat/
│   ├── DualLoaderProcessorProvider.java        # 注册处理器 + 桥接 Mixin 配置
│   ├── aw/                                     # Access Widener 侧
│   │   ├── AccessWidenerEntry.java
│   │   ├── AccessWidenerFile.java
│   │   ├── AccessWidenerFormatException.java
│   │   ├── AccessWidenerParser.java
│   │   ├── ClassHierarchySource.java
│   │   ├── FabricAccessWidenerEngine.java
│   │   ├── FabricAccessWidenerProcessor.java
│   │   ├── ModAccessWidenerSource.java
│   │   └── DirectoryAccessWidenerSource.java
│   └── mixin/                                  # Mixin 配置桥侧
│       ├── FabricMod.java / FabricMetadata.java
│       ├── Env.java / FabricModParser.java
│       ├── MixinConfigSink.java / FmlMixinConfigSink.java
│       ├── FabricMixinConfigBridge.java
│       ├── FabricModSource.java / DirectoryFabricModSource.java
├── src/main/resources/META-INF/services/...    # 三个 ServiceLoader 注册文件
└── src/test/java/dev/mcloader/compat/
    ├── aw/SelfTest.java                        # 32 项断言
    ├── aw/OrderingTest.java                    # 6 项顺序断言
    └── mixin/BridgeTest.java                   # 24 项桥接断言
```

运行：

```bash
cd compat && bash build.sh
# compiled 54 classes
# SelfTest:      32 passed, 0 failed
# OrderingTest:   6 passed, 0 failed
# BridgeTest:    24 passed, 0 failed
```

几个实现取舍：

- **`transitive-*` 用反查而非正向传播**。运行时拿不到全量类列表，无法从 target 向下枚举子类；只能在每个类加载时沿 superName / interfaces 向上走，命中 transitive owner 就施加。两级缓存（直接父节点、祖先集合）+ 深度上限 64 + visited 集合。没有 transitive 条目的 mod 走纯 `HashMap` 路径，零额外开销。
- **`link()` 里适配 `BytecodeProvider`**。FML 的 `BytecodeProvider.getByteCode()` 收点分隔名，AW 里是内部名，`replace('/', '.')` 转换；返回的是"前面的处理器已施加完"的字节码，正好能读干净的 superName。
- **`intermediary` 命名空间直接拒绝**。不静默忽略——静默忽略的症状是运行期 `NoSuchFieldError`，堆栈指向 mixin 目标类，排查成本差一个数量级。`rejectedFiles()` 暴露给 provider 打明确日志。
- **`FmlMixinConfigSink` 只有一个反射点**：`FMLMixinService.addMixinConfigContent(String, byte[])` 在 loader 内部包里，直接引用会把模块绑死在 fancymodloader 编译产物上；Mixin 自己的 `Mixins` / `FabricUtil` / `Config` 都是公开 API，直接调用。
- **配置注册顺序**：先 `addMixinConfigContent`，再 `Mixins.addConfiguration`，最后 `Config.decorate(FabricUtil.KEY_MOD_ID / KEY_COMPATIBILITY)`。装饰的兼容级别取 `COMPATIBILITY_0_17_1`，与 `MixinFacade.DEFAULT_BEHAVIOUR_VERSION` 一致。
- **不提供 `build.gradle`**。真实工程要把本模块塞进 NeoForge mod 工程才能拿到 `net.neoforged.fancymodloader:loader` 与 Mojang 发包；这里刻意用直接 javac 编译真实 SPI 源码 + 真实 sponge-mixin 的方式，保证验证可复现且不依赖外部仓库坐标。

**尚未完成**：

1. `ModAccessWidenerSource` / `FabricModSource` 的生产实现：遍历 `LoadingModList` → `IModFile`，读 `fabric.mod.json` 的 `"accessWidener"` 与 `"mixins"` 字段，用 `modFile.getContents().readFile(path)` 取内容。现已提供等价的目录型实现用于验证，接口已留好。
2. 用真实 mod 跑一次端到端，确认崩溃报告里 `Class Processors` 段出现 `mcloader:fabric_access_widener` 的非零计数，且两个 mixin 配置都出现在 Mixin 的 config 列表里。

## 附录 D：不改两边源码、做成独立工具的可行性

 NeoForge 26.3 对外暴露的 ServiceLoader 扩展点（在 `fml/loader/src/main/resources/META-INF/services/` 中可见）：

| 扩展点 | 用途 | 本方案是否已用 |
|---|---|---|
| `net.neoforged.neoforgespi.transformation.ClassProcessorProvider` | 往字节码链插处理器 | 已用（AW 节点） |
| `net.neoforged.neoforgespi.locating.IModFileReader` | 把 `JarContents` 变成 `IModFile`，可识别 `fabric.mod.json` | 未用，可做 |
| `net.neoforged.neoforgespi.language.IModLanguageLoader` | 为 mod 建 `ModContainer`、调入口点 | 未用，可做 |
| `net.neoforged.neoforgespi.EarlyBootstrapper` | mod 发现前的引导 | 未用，可做 |
| `net.neoforged.neoforgespi.locating.IDependencyLocator` | 自定义依赖定位 | 未用，视需要 |

分三层判断：

1. **字节码层（Mixin + AT/AW）——已实现**。不需要改任何一边源码，靠上面的 `ClassProcessorProvider` 与 Mixin 公开 API 就够了。
2. **Loader API 层（mod 发现 / 入口点 / `FabricLoader` API）——可做，但等于写一个兼容层**。用 `IModFileReader` 读 `fabric.mod.json` 并翻译成 `IModInfo`；用 `IModLanguageLoader` 调 `ModInitializer`；由独立 jar 提供 `net.fabricmc.loader.api.*` 的实现类。这就是 Sinytra Connector 一类项目的做法。硬墙在 `fabric-api`：它有一大片自己的 mixin 与 `net.fabricmc.fabric.api.*` 表面，且部分设计依赖 Fabric 的网络/注册事件语义，无法只靠翻译元数据覆盖。
3. **物理类加载器层——不可行**。不能让 `KnotClassLoader` 和 NeoForge 的 `TransformingClassLoader` 同时变换同一批游戏类：那会变成两个 `MixinBootstrap` 单例、两份 `ClassInfo` 缓存、两次帧重算。Fabric 侧必须退化为"不加载游戏、只提供 API 与 mixin 的代理"。

关于**探针 / javaagent**：技术上可以用 ByteBuddy 织入 `FMLLoader.createClassProcessorSet`、`MixinFacade.addMixins` 或 `KnotClassDelegate`，达到和扩展点一样的效果；但它对版本强耦合、与 JPMS 模块层冲突，而且 NeoForge 已经把需要的口子开好了，没有收益。只在"目标版本既不开放扩展点又不能改源码"时才值得考虑。

## 附录 E：作为独立工具打包，而不是 mod

`FMLLoader.LaunchContextAdapter.loadServices()` 的实现只有一行：

```java
public <T> Stream<ServiceLoader.Provider<T>> loadServices(Class<T> serviceClass) {
    // We simply rely on thread context classloader to be correct
    return ServiceLoader.load(serviceClass).stream();
}
```

FML 收集 `ClassProcessorProvider` / `IModFileReader` / `IModLanguageLoader` / `EarlyBootstrapper` 时，TCL 都还是**启动类加载器**（TCL 到 `TransformingClassLoader` 的切换发生在 `FMLLoader` 第 404 行，晚于这些调用）。因此：

- 工具 jar 放在 JVM **启动 classpath** 上，它的 `META-INF/services` 就会被 FML 发现；
- `loadEarlyServices()` 还会把 provider 所在的 jar 加入 `locatedPaths`，FML 后续不会把它当成 mod 再扫一遍；
- 不需要 `neoforge.mods.toml`，不要放进 `mods/`，不会产生 ModContainer，不进 mod 列表，不参与依赖解析。

`compat/build-tool.sh` 就是按这个方式打包的：

```bash
cd compat && bash build-tool.sh
# built: compat/build/mcloader-compat-tool.jar
# 40K，含 3 个 META-INF/services 文件，不含任何 net/neoforged/** 类
```

两种启动方式任选其一：

```bash
# 方式 A：agent（JVM 会把 agent jar 追加到 system class path）
java -javaagent:mcloader-compat-tool.jar <原有 NeoForge 启动参数>

# 方式 B：直接放启动 classpath（Windows 用分号分隔）
java -cp "mcloader-compat-tool.jar;<原有启动classpath>" <主类> <参数>
```

`ToolAgent.premain()` 是空的——它存在的唯一目的是提供 `-javaagent` 这个更省事的挂载方式，**不做任何字节码织入**。和探针方案的区别正在这里：探针需要改写 `FMLLoader` / `MixinFacade` 的字节码，而这里只是让一个带 service 文件的普通 jar 被 JVM 正常发现。

剩余边界：Fabric mod 的 jar 仍在 `mods/` 里，要让 FML 认出它们，需要同一工具 jar 里再提供 `IModFileReader` 实现（它也是从 TCL 发现的非 mod provider）。这一步尚未实现，原因见附录 D 第 2 条。

## 附录 F：双加载器都运行、各扫各 mod 的注入点

目标架构与附录 E 的"NeoForge 单加载器 + 插件"不同：Fabric 与 NeoForge 都真实启动，各自完成自己的 mod 扫描与入口点调用，工具只负责让二者共享同一份游戏类、同一份 Mixin 运行时。

从两边源码中定位到的注入点（均不需要改源码）：

| 位置 | 源码 | 需要做的注入 |
|---|---|---|
| `FabricLauncherBase.setLauncher(FabricLauncher)` | `fabric-loader/.../launch/FabricLauncherBase.java:71` | **public static**，可直接塞一个由 NeoForge TCL 支撑的 `FabricLauncher` 实现。该接口只有 13 个方法，桥接可行 |
| `FabricMixinBootstrap.init()` | `fabric-loader/.../launch/FabricMixinBootstrap.java:56-59` | 它会设置 `mixin.service=MixinServiceKnot`、`mixin.bootstrapService=...KnotBootstrap` 再 `MixinBootstrap.init()`。必须阻止它覆盖 NeoForge 已经设好的 `FMLMixinService` |
| `MixinServiceKnot.transformer` | `fabric-loader/.../launch/knot/KnotClassDelegate.java:121-142` | Fabric 绕过全局 `MixinService`，直接 `MixinServiceKnot.getTransformer()` 创建**第二个** transformer。即使 MixinBootstrap 是全局单例，这里仍会产生两份 `ClassInfo` 缓存；必须把该静态 transformer 指向 FML 的 transformer |
| `FabricTransformer.transform()` | `fabric-loader/.../transformer/FabricTransformer.java:44-70` | AW 由 ClassTweaker 施加。需要禁用该步，改由 `fabric:access_widener` 处理器统一施加，否则 AW 会跑两遍 |
| `FMLMixinService` 配置注册 | 本仓库 `compat/.../FmlMixinConfigSink.java` | 已实现：Fabric mod 的 mixin 配置在 PREINIT 期间注册进 FML 的 Mixin 服务 |

**结论**：机制上可行，但工具的性质从"扩展插件"变成了"启动期协调器"，职责是强行收敛三个全局单例：游戏类定义、Mixin transformer、访问标志修改入口。任何一项没收住，症状都是两份 `ClassInfo`、重复注入或 `VerifyError`。

**本环境无法完成 server 端实测**：NeoForge maven 域名被代理拦截（502），本地无可用加载器/server jar。Mojang piston 与 Fabric maven 可达，但缺 NeoForge 侧产物无法组成完整启动链。需要在能访问 `maven.neoforged.net` 的环境里，用真实 server dist 做端到端验证。

## 附录 G：真实 server 端验证（26.3.0.119）

通过本地代理拿到 NeoForge installer 与 Fabric Loader，装好了 NeoForge 26.3.0.119 server，并做了真实启动验证。

**产物**：`runtime/artifacts/`（installer / fabric-loader / server.jar）、`runtime/neoforge-server/`（已安装服务端）、`compat/build/mcloader-compat-tool.jar`。

**启动方式**：

```bash
java -javaagent:mcloader-compat-tool.jar \
     -Dmcloader.fabricMods.dir=.../runtime/testmods \
     @test_args.txt nogui
```

**测试 mod**：`runtime/testmods/fabricmod/` 是一个纯 Fabric 格式 mod（`fabric.mod.json` + `test.mixins.json` + `test.accesswidener`），其中 mixin 在 `net.minecraft.server.Main.main` 的 HEAD 打印标记，AW 把 `Main.LOGGER` 放宽为 public。

**实测日志**：

```
[MCLoader/Compat] tool agent loaded (no bytecode instrumentation)
[MCLoader/Compat] createProcessors invoked (ServiceLoader discovery from launch classloader)
[MCLoader/Compat] Registered Fabric mixin config test.mixins.json (test-fabric-mod)
[MCLoader/Compat] Registering fabric_access_widener with 1 entries from 1 file(s)
[FABRIC-MIXIN-BRIDGE] injected into Main.main
[DedicatedServer]: Done (0.369s)! For help, type "help"
```

**结论**：工具作为独立 jar（非 mod）以 `-javaagent` 挂载时，FML 能从启动类加载器发现 `ClassProcessorProvider`；Fabric mod 的 mixin 配置与 AW 都被正确注册，mixin 实际注入到了游戏主类，服务端正常完成启动。这验证了**字节码层**在真实 server 上可用。

**未覆盖**：Fabric Loader 自身没有运行，所以 mod 发现/入口点仍由工具自己的目录型 source 代替；附录 F 的"两个加载器都运行"架构尚未实现和验证。

## 附录 H：双加载器架构实现与 server 实测（通过）

附录 F 的架构已经落地并在真实 26.3 server 上跑通。实现位于 `compat/src/main/java/dev/mcloader/compat/dual/`：

| 类 | 作用 |
|---|---|
| `ToolAgent` | 可选 `-Dmcloader.dual=true`，向 `net.minecraft.server.Main.main` 的 HEAD 织入 `DualLoaderBootstrap.bootstrap()`；默认不织入 |
| `BridgeFabricLauncher` | `FabricLauncher` 的 13 个方法全部委托给 NeoForge 的 `TransformingClassLoader`；`getClassPath()` 返回 Fabric 自己 mods 目录里的 jar |
| `BridgeGameProvider` | 只提供 26.3 版本信息与 mods 目录；`launch()` 空实现，`BuiltinTransform` 返回空集（不让 Fabric 启动游戏、不再做一份 AW/环境剥离） |
| `DualLoaderBootstrap` | 在 TCL 就位后设置 launcher、调用 `FabricLoaderImpl.load()/freeze()`、调用 Fabric 入口点；不调用 `FabricMixinBootstrap.init()` |

关键注入点：

- `FabricLauncherBase.setLauncher()` 是 public static，无需补丁即可替换 launcher
- Fabric 的 mods 目录由系统属性 **`fabric.modsFolder`** 决定（不是 `mcloader.fabricModsDir`，后者是工具自己的桥接源）
- 全局 Mixin 服务保持 `Service=FML`，日志中确认没有第二个 transformer

### 实测命令

```bash
java -javaagent:mcloader-compat-tool.jar \
     -Dmcloader.dual=true \
     -Dmcloader.fabricModsDir=<工具桥接用的 Fabric 格式 mod 目录> \
     -Dfabric.modsFolder=<Fabric Loader 自己扫描的 mods 目录> \
     @dual_args.txt nogui
```

`dual_args.txt` 在 NeoForge 原有 classpath 上追加了 `fabric-loader.jar` 与测试 mod jar。

### 实测日志

```
[mixin/] SpongePowered MIXIN Subsystem ... Service=FML Env=SERVER
[MCLoader/Compat] Registered Fabric mixin config test.mixins.json (test-fabric-mod)
[MCLoader/Compat] Registering fabric_access_widener with 1 entries from 1 file(s)
[MCLoader/Dual] bootstrap: TCL=...TransformingClassLoader
[MCLoader/Dual] Fabric discovered 4 mod(s): [dual-test-mod, fabricloader, java, mixinextras]
[MCLoader/Dual] hasEntrypoints(main)=true
[MCLoader/Dual] Fabric entrypoint: dualtest.TestInitializer
[FABRIC-ENTRYPOINT] dual-test-mod onInitialize called by Fabric Loader
[FABRIC-MIXIN-BRIDGE] injected into Main.main
[DedicatedServer]: Done (0.215s)! For help, type "help"
```

**结论**：NeoForge 与 Fabric Loader 在同一 JVM 内同时运行；NeoForge 负责游戏启动与字节码链，Fabric Loader 自己完成 mod 发现、解析与入口点调用；工具的 mixin 配置桥与 AW 处理器照常生效；只有一个 Mixin 服务（FML）。

### 已知限制

- Fabric mod 的类只能从启动 classpath 加载（桥接 launcher 的 `addToClassPath` 无法真正把 jar 加进 TCL）；实测中已把测试 mod jar 追加到 classpath。生产实现需要换成支持动态添加的类加载器或预先展开 mod jar。
- Fabric 侧没有调用 `FabricMixinBootstrap.init()`，所以 `net.fabricmc.loader.impl` 里依赖 `MixinServiceKnot` 静态字段的 Fabric 内部代码不可用；普通 mod 的 mixin 走 FML 服务没有问题。
- 尚未验证 `fabric-api` 这类深度集成 mod；按附录 D 的分析，它仍是主要硬墙。

## 附录 I：双加载器交叉 mod 测试（通过）

在附录 H 的基础上，两边各放了一个真实的自定义 mod，并故意让它们**注入同一个方法、改同一个字段**：

| 侧 | mod | 内容 |
|---|---|---|
| Fabric | `dual-test-mod`（`runtime/fabric-mods/`） | `ModInitializer` 入口点 + mixin 注入 `Main.main` HEAD + AW 放宽 `Main.LOGGER` |
| NeoForge | `dual_neoforge_test`（`runtime/neoforge-server/mods/`） | `@Mod` 类 + mixin 注入 `Main.main` HEAD + AT 放宽 `Main.LOGGER` |

两个 mixin 注入同一个方法，用来验证叠加顺序；AW 与 AT 改同一个字段，用来验证幂等。

**实测日志**：

```
[MCLoader/Compat] Registered Fabric mixin config test.mixins.json (test-fabric-mod)
[MCLoader/Compat] Registering fabric_access_widener with 1 entries from 1 file(s)
[MCLoader/Dual] Fabric discovered 4 mod(s): [dual-test-mod, fabricloader, java, mixinextras]
[MCLoader/Dual] Fabric entrypoint: dualtest.TestInitializer
[FABRIC-ENTRYPOINT] dual-test-mod onInitialize called by Fabric Loader
[FABRIC-MIXIN-BRIDGE] injected into Main.main
[NEOFORGE-MIXIN] injected into Main.main
[NEOFORGE-MOD] dual_neoforge_test constructed
[DedicatedServer]: Done (0.254s)! For help, type "help"
```

崩溃堆栈中的 transformer 链也印证了顺序：

```
neoforge:access_transformer, neoforge:access_transformer,
neoforge:mixin[APP:test.mixins.json:MainMixin from mod test-fabric-mod,
              APP:dualneoforge.mixins.json:MainNeoForgeMixin from mod dual_neoforge_test]
```

Fabric 的 mixin 配置先注册、NeoForge 的后注册，两个注入都生效且没有互斥；AT 与 AW 同时放宽同一字段没有冲突。

**踩坑记录**：第一次 NeoForge mod 把 `@Mod` 类放在 mixin 包 `dualneoforge.*` 里，Mixin 报 `IllegalClassLoadError: ... is in a defined mixin package ... and cannot be referenced directly`。把 `@Mod` 类移到独立包 `dualmod` 后通过。这是测试 mod 的写法问题，与共存机制无关。

## 附录 J：fabric-api 全量验证（通过，26.3.0.119）

这一节记录 `fabric-api 0.169.0+26.3`（45 个 jar-in-jar 子模块）在双加载器下的完整启动验证。
结论：**server 能启动到 `Done` 并稳定运行**，`fabric:biome_modifier` 动态 registry 被正确桥接，
Fabric Loader 仍是 mod 发现/解析/入口点调用的唯一权威。

### J.1 与 vanilla 的差异：三个必须由工具补的缺口

| 缺口 | vanilla / Fabric 单加载器怎么工作 | 双加载器下为什么失效 | 工具怎么补 |
| --- | --- | --- | --- |
| 类可见性 | Fabric mod 类由 Knot 的 classloader 加载，能看见 Minecraft 类 | Fabric mod 类若由 system classloader 加载，看不见 NeoForge TCL 里的游戏类 | 在 TCL 创建前，把 Fabric mod jar + jar-in-jar 合并成一个模块注入 `gameContent` |
| Mixin 配置 | `FabricMixinBootstrap` 把各 config 喂给 Knot 的 Mixin 服务 | 全进程只能有一个 `org.spongepowered.asm`，服务必须是 `FML` | 在 PREINIT 期间、`gotoPhase(INIT)` 之前把 Fabric config 注册进 `FMLMixinService` |
| 动态 registry | `WorldLoaderMixin.modifyLoadedEntries()` 用 `DynamicRegistries.getWorldRegistries()` 替换 load 入参 | NeoForge 改了 `RegistryDataLoader.load` 的签名/参数，该 mixin 注入点消失（`Scanned 0 target(s)`） | 在 `RegistryDataLoader` 私有 `load` 的 HEAD 包住 registry-data 列表参数，补进 Fabric 新增的 key |

前两个缺口在前面的附录里已解决（`FabricGameLayerInjector`、`FabricMixinConfigBridge`）。第三个是本次新增。

### J.2 `fabric:biome_modifier` 缺失的完整因果链

`Missing registry: ResourceKey[minecraft:root / fabric:biome_modifier]` 的调用栈是：

```text
BiomeModificationImpl.getSortedModifiers(RegistryAccess)      <- lookupOrThrow(BIOME_MODIFIER)
  BiomeModificationImpl.finalizeWorldGen(RegistryAccess)
    MinecraftServer.handler$...$finalizeWorldGen              <- fabric-biome-api-v1 的 mixin
      MinecraftServer.<init>
```

`fabric:biome_modifier` 本身在 `BiomeModifiersImpl.onInitialize()` 里通过
`DynamicRegistries.register(BiomeModifiers.REGISTRY_KEY, BiomeModifier.CODEC)` 注册，
落在 `DynamicRegistriesImpl.WORLD_REGISTRIES`。正常路径由 `WorldLoaderMixin` 把它塞进
`RegistryDataLoader.load(...)` 的 registry-data 列表，随后冻结进 `RegistryAccess`。

双加载器下这条 mixin 因为 NeoForge 改写了 `RegistryDataLoader.load` 而**无法应用**，于是 registry
从未被创建，`lookupOrThrow` 必然失败。这不是"顺序问题"，而是**注入点消失**。

### J.3 桥接点：`RegistryDataLoader` 私有 `load` 的 HEAD

NeoForge 26.3 的 `RegistryDataLoader` 有 4 个公开 `load` 重载，全部汇聚到：

```text
private static CompletableFuture<RegistryAccess$Frozen> load(
        RegistryDataLoader$LoaderFactory, List<HolderLookup$RegistryLookup<?>>,
        List<RegistryDataLoader$RegistryData<?>>, Executor, boolean)
```

这正是原版里 Fabric mixin 想改的位置。工具在该方法 HEAD 织入：

```text
ALOAD 2
INVOKESTATIC dev/mcloader/compat/dual/FabricDynamicRegistryBridge
        .mergeWorldRegistries(Ljava/util/List;)Ljava/util/List;
ASTORE 2
```

`FabricDynamicRegistryBridge` 位于 system classloader，用**反射**访问 TCL 游戏层里的 Fabric 类
（不能直接 import，否则工具 jar 会绑定到错误的 classloader）。关键约束有三个：

1. **必须用 TCCL 找游戏类**：本类的 classloader 看不见 TCL 层的 `fabric-api`。
2. **只处理 world registry 那一次调用**：同一个私有 `load` 也被 reloadable registry 复用，
   那时列表里没有 vanilla world registry。若不判断，第二次会塞进整份 world 列表，触发
   `Duplicated registry ... minecraft:test_environment`。判断方式是引用相等
   （`RegistryDataLoader.WORLD_REGISTRIES == 入参`），退化时按内容匹配 `worldgen/biome`。
3. **只补 Fabric 新增的 key**：读 `DynamicRegistriesImpl.FABRIC_DYNAMIC_REGISTRY_KEYS`，
   排除 vanilla / NeoForge 自己的 registry，避免重复。

最终只补 1 条：

```text
[MCLoader/Dual] registry bridge: +1 Fabric dynamic world registries
        [ResourceKey[minecraft:root / fabric:biome_modifier]]
```

紧接着 BiomeModificationImpl 正常执行，证明 registry 真的进了 `RegistryAccess`：

```text
[ne.fa.fa.im.bi.mo.BiomeModificationImpl]: Applied 0 biome modifications
        to 0 of 67 new biomes in 1.859 ms
```

（"0 modifications" 是因为测试环境没有 datapack 提供 biome modifier；关键是它**能查到 registry**，
不再抛 `Missing registry`。）

### J.4 实测命令与结果

```bash
java -javaagent:'D:/WorkSpace/MCLoader/compat/build/mcloader-compat-tool.jar' \
  -Dmcloader.dual=true \
  -Dmcloader.optionalMixinConfigs='<17 个与 NeoForge 补丁冲突的 fabric-api config>' \
  -Dmcloader.disabledMixinClasses='BootstrapMixin,MappedRegistryMixin,BuiltInRegistriesMixin,BlocksMixin,RegistryMixin,MainMixin,RegistryDataLoaderMixin,WorldLoaderMixin,ServerWatchdogMixin' \
  -Dmcloader.disabledAccessWideners='fabric-biome-api-v1.classtweaker' \
  -Dfabric.modsFolder='D:/WorkSpace/MCLoader/runtime/fabric-mods' \
  @../fapi_args2.txt nogui
```

关键日志（`runtime/neoforge-server/boot-fapi37.log`）：

```text
mixin/]: SpongePowered MIXIN Subsystem Version=0.8.7 ... Service=FML Env=SERVER
[MCLoader/Dual] game layer inject: module dual.test.mod ... (merged 47 jar(s))
[MCLoader/Dual] Fabric discovered 44 mod(s): [...]
[MCLoader/Dual] mod set reconciled: 40 bridged mod(s) are all present in Fabric Loader
[NEOFORGE-MIXIN] injected into Main.main
[NEOFORGE-MOD] dual_neoforge_test constructed
[MCLoader/Dual] Fabric entrypoint: net.fabricmc.fabric.impl.biome.modification.data.BiomeModifiersImpl
[MCLoader/Dual] registry bridge: +1 Fabric dynamic world registries [fabric:biome_modifier]
[ne.fa.fa.im.bi.mo.BiomeModificationImpl]: Applied 0 biome modifications to 0 of 67 new biomes
[minecraft/DedicatedServer]: Starting minecraft server version 26.3
[minecraft/DedicatedServer]: Preparing level "testworld"
[minecraft/DedicatedServer]: Done (0.338s)! For help, type "help"
[ne.ne.ne.se.pe.PermissionAPI]: Successfully initialized permission handler neoforge:default_handler
[minecraft/MinecraftServer]: Server empty for 60 seconds, pausing
```

错误检查：

```text
grep -cE "Missing registry|Duplicated registry|Critical injection failure|FatalStartupException|Failed to start the minecraft server"
0
```

### J.5 已验证通过 / 仍需降级的部分

**已验证真实可用（无需降级）：**

- Fabric Loader 自主发现 44 个 mod（含 40 个 server 侧 fabric-api 子模块），工具预读集合与之一致
- 40 个 Fabric 入口点被 Fabric Loader 解析并调用（含 biome / attachment / registry-sync / tag / recipe）
- 游戏类可见性：Fabric mod 类能看到 NeoForge TCL 里的 Minecraft 类
- 动态 registry：`fabric:biome_modifier` 正确进入 `RegistryAccess`
- NeoForge 侧 mod + mixin + AT 与 Fabric 侧 mixin + AW 同时生效
- 服务端世界加载、区块准备、权限处理器初始化、稳定 tick

**仍需显式降级（NeoForge 补丁导致注入点消失，非顺序冲突）：**

| 类别 | 数量 | 代表 | 原因 |
| --- | --- | --- | --- |
| Mixin config 整份禁用 | 17 | menu / networking / recipe / content-registries / particles / entity-events / dimensions / item / transfer / events-interaction / lifecycle / object-builder / tag / resource-conditions / advancement / loot / resource-loader-v1 | 目标方法被 NeoForge 补丁改动，`Scanned 0 target(s)` |
| 单 mixin 类禁用 | 9 | Bootstrap / MappedRegistry / BuiltInRegistries / Blocks / Registry / Main / RegistryDataLoader / WorldLoader / ServerWatchdog | 同上；`WorldLoaderMixin` 的功能已由 J.3 的桥接替代 |
| Access widener | 1 | `fabric-biome-api-v1.classtweaker` | NeoForge coremod `ReplaceFieldWithGetterAccess` 与 biome `climateSettings` 字段语义冲突 |

**这些降级不是"共存失败"，而是"Fabric API 针对 vanilla 字节码写的注入点，在 NeoForge 改写过的字节码上不存在"。**
要彻底消除，需要为每个模块做与 J.3 同级别的精确桥接（例如 networking 的 channel 注册、
item 的组件构建器、tag 的文件加载）。这属于逐模块适配工作量，不是架构层面的阻塞。

### J.6 工具边界（再次确认）

- 工具 jar 不含 `net/neoforged/**`，不含 `neoforge.mods.toml`，不产生 `ModContainer`，不在 `mods/`
- Fabric mod 的发现、依赖解析、冻结、入口点调用全部由 `FabricLoaderImpl` 自己完成；
  工具只调用 `load()` / `freeze()` / `invokeEntrypoints()`，并做集合对账
- 补的三处全是**加法**：TCL 创建前加 game layer 模块、Mixin 注册窗口前加 config、
  `RegistryDataLoader.load` 入口加 registry 列表合并
- 未修改 Fabric Loader、NeoForge、FML、Mixin 任何源码

## 附录 K：真实 mod 混合部署测试（RebornCore / TechReborn / AE2 / GuideME）

用户把真实 mod 直接放进 NeoForge 的 `mods/` 目录，验证双加载器在**真实混合部署**下的行为。
这与前面的合成测试有本质区别：真实 mod 会在 `onInitialize` 里注册 registry、依赖 fabric-api 的
接口注入、并且 jar-in-jar 层级更深。

### K.1 部署形态

```text
runtime/neoforge-server/mods/
├── RebornCore-6.2.2.jar              (Fabric, fabric.mod.json)
├── TechReborn-6.2.2.jar              (Fabric, jar-in-jar: RebornCore + energy)
├── fabric-api-0.169.0+26.3.jar       (Fabric, 45 个 jar-in-jar)
├── appliedenergistics2-26.3.2-alpha.jar  (NeoForge, neoforge.mods.toml)
├── guideme-26.3.7-alpha.jar              (NeoForge)
└── dual-neoforge-test.jar                (NeoForge, 测试用)
```

**同一个目录里混放两种加载器的 mod**，这是真实用户的部署方式，也是本工具必须支持的形态。

### K.2 必要的代码修正：不能把 NeoForge mod 塞进 Fabric game layer

`FabricGameLayerInjector` 原先会把 `mods/` 下**所有** jar 都加入 game layer。混放场景下这会把
NEoforge mod（ae2 / guideme）也塞进去，与 FML 自己的 game layer 重复。

修正为只收含 `fabric.mod.json` 的 jar：

```java
for (var jar : jars) {
    if (!isFabricMod(jar)) {
        LOGGER.debug("game layer inject: skip non-Fabric jar {} (no fabric.mod.json)", jar.getFileName());
        continue;
    }
    out.add(jar);
    out.addAll(extractNestedJars(jar));
}
```

实测确认分工正确——NeoForge 侧自己识别并跳过了 Fabric mod：

```text
[FabricLoader]: Found 3 non-fabric mods:
    - appliedenergistics2-26.3.2-alpha.jar
    - dual-neoforge-test.jar
    - guideme-26.3.7-alpha.jar
Loading warnings encountered:
    - File mods/fabric-api-0.169.0+26.3.jar is a Fabric mod and cannot be loaded
    - File mods/RebornCore-6.2.2.jar is a Fabric mod and cannot be loaded
    - File mods/TechReborn-6.2.2.jar is a Fabric mod and cannot be loaded
```

两边各自识别、各自跳过对方的 mod，没有任何一方需要"理解"对方的元数据格式。

### K.3 入口点时机的最终修正（关键）

真实 mod 暴露了合成测试看不出的问题。`reborncore.RebornCore.onInitialize` 会直接注册
sound_event；`team_reborn_energy` 会注册 data_component_type。这些调用必须在 registry 冻结前完成。

实测把注入点从"`Registry initialization` 任务之后"改到 **`GameData.postRegisterEvents()` 之前**：

```text
CommonModLoader.begin() 的 "Registry initialization" 任务体：
  RegistryManager.postNewRegistryEvent()
  GameData.unfreezeData()          <- 解冻
  [工具在这里插入 Fabric 入口点调用]
  GameData.postRegisterEvents()    <- NeoForge 自己的 RegisterEvent
  GameData.freezeData()            <- 冻结
```

ASM 侧匹配 `INVOKESTATIC net/neoforged/neoforge/registries/GameData.postRegisterEvents` 并在其前插入。
修正后 `Registry is already frozen (trying to add key .../reborncore:block_dismantle)` 消失。

### K.4 入口点去重（关键）

Fabric 有两种入口点声明形式，需要两种适配类型：

- `Class implements ModInitializer` → `Object.class` 能实例化，`Runnable.class` 不能
- `Class::staticMethod` → `Runnable.class` 能代理，`Object.class` 不是接口

两遍全量调用会导致**同一条入口点执行两次**：

```text
IllegalStateException: Packet type Type[id=c:version] is already registered!
IllegalStateException: Packet type Type[id=minecraft:register] is already registered!
```

修正为两遍共用指纹集合，每条只执行一次：

```java
var fingerprint = providerId + "#" + entrypointClass.getName();
if (!executed.add(fingerprint)) {
    continue; // 另一遍已经执行过
}
```

### K.5 真实 mod 暴露的三类新问题

| 问题 | 触发者 | 根因 | 性质 |
| --- | --- | --- | --- |
| `Registry is already frozen` | RebornCore / Reborn Energy | 入口点调用晚于 `freezeData()` | **已修复**（K.3） |
| `Packet type ... is already registered!` | fabric-networking | 入口点被执行两次 | **已修复**（K.4） |
| `TaggedChoice cannot be cast to TaggedChoiceExtension` | fabric-dimensions | `TaggedChoice` 在 system classloader（datafixerupper 是库），`TaggedChoiceExtension` 在 TCL——跨加载器类型不兼容 | **不可调和**，必须禁用 |
| `parentsPredicate is null` | fabric-resource-loader-v1 | `PackMixin` 的隐式字段初始化只合并进一个构造器，`Pack` 有 public/private 两个 | **Mixin 语义限制**，见 K.6 |

### K.6 `PackMixin.parentsPredicate` 的 Mixin 语义限制

`PackMixin` 没有在构造器上写 `@Inject`，它依赖 Mixin 的**隐式字段初始化合并**：

```java
private Predicate<Set<String>> parentsPredicate = DEFAULT_PARENT_PREDICATE;
```

Mixin 会把这条赋值合并进目标类的构造器。但 26.3 的 `Pack` 有两个构造器：

```text
public  Pack(location, resources, metadata, selectionConfig)  -> 委托给 ↓
private Pack(location, resources, metadata, selectionConfig, children)
```

当 Mixin 只把初始化塞进其中一个分支时，走另一分支创建的实例会留下 `null`，随后
`ModPackResourcesUtil.refreshAutoEnabledPacks()` → `fabric$parentsEnabled()` 抛 NPE。

**尝试过但不可行的修法**：在 agent 里给 `Pack` 的所有构造器补 `GETFIELD parentsPredicate` 判空。
不可行的原因：agent transformer 在 **FML Mixin 之前**运行，那时 `Pack` 还没有这个字段
（它是 Mixin 应用时才加入的），`GETFIELD` 会让字节码校验直接失败。要修必须在 Mixin **之后**再
transform 一次，但那已经超出"启动期协调"的范畴，且需要处理 Mixin 的类重定义约束。

**结论**：这是 Fabric API 自身对"单构造器"的隐含假设与 26.3 `Pack` 双构造器现实的冲突，
需要 Fabric API 侧把字段声明改成在方法内惰性初始化（`if (f == null) f = DEFAULT;`）才能根治。

### K.7 精确禁用 vs 整份禁用（重要改进）

前期为了推进，我用 `mcloader.optionalMixinConfigs` **整份禁用** 17 个 fabric-api config。
真实 mod 测试证明这是错误策略：被禁 config 里的 API 语义随之消失，mod 调用时抛
`UnsupportedOperationException: Implemented via mixin` 或 `Unsupported registry: minecraft:menu`。

改为**只禁具体的 mixin 类**，让同一 config 里其余条目正常注入。实测对比：

| 策略 | mixin config 禁用 | 单类禁用 | 结果 |
| --- | --- | --- | --- |
| 旧（附录 J） | 17 份 | 9 个 | fabric-api 能启动，但真实 mod 全部失败 |
| 新（本节） | **0 份** | 32 个 | 真实 mod 的 registry 注册、入口点、loot 构建全部通过 |

自动发现流程（迭代到不再出现 `Critical injection failure`）产出的清单保存在
`runtime/mods-disabled-mixins.txt`。

几个典型误判修正：

- `MappedRegistryMixin`：禁掉后 `BuiltInRegistries.MENU` 不再实现 `ListenableRegistry`，
  导致 `Unsupported registry: minecraft:menu`。**必须启用**。
- `RegistryMixin`：给 `Registry` 接口注入 `FabricRegistry`，是 registry 事件的基础。**必须启用**。
- `PackMixin`：禁掉后 `Pack` 不实现 `FabricPack`，`ModResourcePackCreator` 直接 CastException。**必须启用**。

### K.8 当前状态

已通过：

- Fabric / NeoForge mod 混放同一 `mods/`，双方各自正确识别并跳过对方的 mod
- Fabric Loader 发现 46 个 mod（含 reborncore / techreborn / team_reborn_energy）
- 工具预读集合与 Fabric Loader 实际发现集合对账一致（42 个）
- Fabric 入口点在 registry 解冻窗口内执行，`Registry is already frozen` 已消除
- 入口点去重生效，`Packet type already registered` 已消除
- loot API、menu API、registry-sync 的接口注入全部生效（`Implemented via mixin` 已消除）
- 32 个精确类禁用后，mixin 层完全通过

未通过（阻塞在最后一环）：

```text
[WARN] [minecraft/Main]: Failed to load datapacks, can't proceed with server load.
Caused by: NullPointerException: Cannot invoke "Predicate.test(Object)" because "this.parentsPredicate" is null
    at Pack.fabric$parentsEnabled(Pack.java:1066)
    at ModPackResourcesUtil.refreshAutoEnabledPacks(ModPackResourcesUtil.java:160)
```

根因是 K.6 的 Mixin 字段初始化限制。这需要 Fabric API 侧修正，或工具做 Mixin 后的二次
transform，两者都超出当前"不改两边源码 + 启动期协调"的设计边界，应作为已知限制记录。

### K.9 日志改造

启动路径上原先用 `System.out.println`，它会同步写、带 autoflush、还要抢 `PrintStream` 的内部锁；
真实 mod 场景日志量放大后会拖慢甚至阻塞加载线程，且与 FML 的 log4j2 输出时序交错。

已全部改为 slf4j（与 `DualLoaderProcessorProvider` 统一）：

```java
private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/Dual");
LOGGER.info("game layer inject: module {} from {} (merged {} jar(s))", name, dir, paths.size());
```

唯一保留 stdout 的是 `ToolAgent.premain` 的第一行——那时 slf4j provider 可能尚未绑定，
需要保证"agent 到底有没有挂上"这条事实一定可见。其余全部走日志后端，由 log4j2 决定落盘方式。

另外修正了一处更危险的问题：`invokeInitializerMethods` 原先用 `t.toString()` 吞掉
`InvocationTargetException`，导致"mod 初始化失败"表现为"启动成功但功能缺失"。
现在真实异常会带完整堆栈抛给日志，并在汇总里按 provider mod 归属。

## 附录 L：四个后续桥接与真实混放最终结果（Done）

附录 K 留下的 `parentsPredicate` 阻塞，经实际取证后全部解决，四个新桥接如下。

### L.1 探针取证：Mixin 注入点真的落错了吗？

新增 `PackFieldProbe`（`-Dmcloader.probePack=true` 时生效），在 `PackRepository.rebuildSelected`
入口枚举全部 Pack 实例、反射读取 `parentsPredicate`。实测：

```text
Pack probe: 11 instance(s), 8 with null parentsPredicate
  - vanilla / minecart_improvements / redstone_experiments / trade_rebalance
  - mod/ae2 / mod/dual_neoforge_test / mod/guideme / mod/neoforge
```

（3 个非 null 的是有 children 的父 pack——**恰好印证注入点落进了 children 循环体**。）

读 Mixin 源码确认机制（`Constructor.findInitialiserInjectionPoint`，DEFAULT 模式）：

```java
// 找"与 mixin 字段同 key 的最后一个 PUTFIELD"，找不到则用"最后一个 INVOKESPECIAL <init>"
} else if (insn.getOpcode() == Opcodes.PUTFIELD && mode == InjectionMode.DEFAULT) {
    if (this.mixinInitialisedFields.contains(key)) { lastInsn = insn; }
}
```

26.3 `Pack` 的 private 构造器**递归 `new Pack(...)` 展开 children**——递归调用的
`INVOKESPECIAL` 成为"最后一个 <init>"，初始化代码被插进循环体。无 children 的实例（绝大多数）
根本不执行那段代码，字段保持 null。

### L.2 桥接一：`mixin.initialiserInjectionMode=safe`

Mixin 自带此选项（`MixinEnvironment.Option.INITIALISER_INJECTION_MODE`），
SAFE 模式把注入点固定在 `super()` 之后。**零源码改动，一个系统属性解决**。
已在 `ToolAgent.premain` 内置（Mixin 环境初始化前读取，晚了无效）：

```java
if (System.getProperty("mixin.initialiserInjectionMode") == null) {
    System.setProperty("mixin.initialiserInjectionMode", "safe");
}
```

复测：`Pack probe: 11 instance(s), 0 with null parentsPredicate`。

### L.3 桥接二：`FabricConditionRewriter`（fabric:load_conditions → neoforge:conditions）

NeoForge 26.3 在 `RegistryLoadTask$PendingRegistration.loadFromResource` 里用
`ConditionalOps.createConditionalCodec(...)` **原生实现了条件加载**——这就是
fabric-resource-conditions 注入点消失的原因（不是被破坏，是被原生实现取代）。
但 JSON key 不同：NeoForge 用 `neoforge:conditions`，真实 Fabric mod 写的是 `fabric:load_conditions`。

新增 `FabricConditionRewriter`：ASM 在该方法 `StrictJsonParser.parse` 之后
（`astore 5`，解析结果所在局部变量）插入重写调用，就地把 fabric 条件翻译成 neoforge 条件：

| Fabric | NeoForge |
| --- | --- |
| `all_mods_loaded: [a,b]` | `and(mod_loaded(a), mod_loaded(b))` |
| `any_mods_loaded: [a]` | `or(...)` |
| `tags_populated: [t]` | `not(tag_empty(t))` |
| `not` / `features_enabled` | `not` / `feature_flags_enabled` |

与已有 `neoforge:conditions` 做 and 合并，不覆盖 NeoForge mod 自己的条件。
实测：TechReborn 依赖 AE2 的 recipe（`all_mods_loaded: [ae2]`）在 AE2 缺席时被正确跳过，
`Unknown registry key: ae2:certus_quartz_dust` 归零。

### L.4 桥接三：AW 条目级过滤 `mcloader.disabledAccessWidenerEntries`

附录 K 里整份禁用 biome classTweaker 导致 `IllegalAccessError: features`——
被连累的 `BiomeGenerationSettings.features` 正是 fabric-biome-api 运行必需的。
新增条目级过滤（`owner#name` 形式），只剔除与 NeoForge coremod
`ReplaceFieldWithGetterAccess` 语义冲突的字段（climateSettings / attributes /
specialEffects / generationSettings / carvers），其余条目照常施加：

```text
Access widener fabric-biome-api-v1!fabric-biome-api-v1.classtweaker: skipped 4 conflicting entries [...]
```

### L.5 桥接四：`Lazy` supplier 包装（featuresPerStep ClassCastException）

```text
Suppliers$NonSerializableMemoizingSupplier cannot be cast to Lazy
    at ChunkGenerator.refreshFeaturesPerStep(ChunkGenerator.java:113)
```

因果链：fabric-biome-api 的 `BiomeModificationImpl` 用 AW 权限直接写
`ChunkGenerator.featuresPerStep`，写入 Guava `Suppliers.memoize(...)`；
NeoForge 26.3 给 `refreshFeaturesPerStep()` 打了补丁，读取时
`checkcast net/neoforged/neoforge/common/util/Lazy` 再 `invalidate()`。

新增 `wrapSupplierForNeoForge`：ASM 拦截 `BiomeModificationImpl` 的每个
`putfield featuresPerStep`，写入前调 `Lazy.of(supplier)`。
`Lazy` 自身实现 `Supplier`，对 Fabric 侧完全透明。

**关键坑**：`Lazy` 必须用 **TCCL** 解析。supplier 由 system classloader 加载
（vanilla 构造链创建的 memoize），用 `supplier.getClass().getClassLoader()` 会找不到
NeoForge 模块里的 `Lazy`，包装静默失效。改成 TCCL 后 wrap 实测被调用 198 次，
ClassCastException 消失。

### L.6 最终结果

Fabric（RebornCore 6.2.2 + TechReborn 6.2.2 + fabric-api 0.169.0，45 个 jar-in-jar）与
NeoForge（dual_neoforge_test）**混放同一 `mods/` 目录**：

```text
[MCLoader/Dual] Fabric discovered 46 mod(s): [...reborncore, techreborn, team_reborn_energy...]
[MCLoader/Dual] mod set reconciled: 42 bridged mod(s) are all present in Fabric Loader
[NEOFORGE-MOD] dual_neoforge_test constructed
[DedicatedServer]: Starting minecraft server version 26.3
[DedicatedServer]: Done (0.237s)! For help, type "help"
[MinecraftServer]: Server empty for 60 seconds, pausing
```

错误 grep 计数 0。工具的 ASM 注入点增至 6 个（Main.main / FMLLoader.create /
CommonModLoader.begin / RegistryDataLoader.load / RegistryLoadTask$PendingRegistration /
BiomeModificationImpl），全部是"加法"，未改任何加载器源码。
精确 mixin 禁用 37 个类，**0 个整份 config 禁用**。

### L.7 加 AE2 后的失败属于 mod 版本不兼容（非工具问题）

把 AE2 26.3.2-alpha 也放进 mods/ 后，`c:certus_quartz` 标签缺失的解析错误回来了。
查证：AE2 26.3.2 的 tag 布局是 `data/c/tags/item/dusts/certus_quartz.json`，
**没有提供 `c:ores/certus_quartz`**；TechReborn 6.2.2 引用的是旧布局。
两个真实 mod 之间的版本不兼容，在纯 Fabric 环境下同样失败。
条件重写器已按设计工作（`all_mods_loaded: [ae2]` 满足、recipe 进入解析），
工具的协调职责到此为止。

## 附录 M：跨加载器 convention tag 不匹配的降级（AE2 在场时也能正常启动）

附录 L.7 记录了「加 AE2 后失败」，当时判定为 mod 版本不兼容并到此为止。本轮把这个问题
一并解决——**AE2 + TechReborn + GuideME + fabric-api + dual_neoforge_test 同时在场，
server `Done (0.451s)`**。

### M.1 失败机制：为什么"AE2 不在就正常，AE2 一在就炸"

TechReborn 有 3 个 recipe 带条件加载：

```json
{
  "fabric:load_conditions": [
    { "condition": "fabric:all_mods_loaded", "values": ["ae2"] }
  ],
  "type": "techreborn:grinder",
  "ingredients": [{ "ingredient": "#c:certus_quartz" }],
  "outputs": [{ "id": "ae2:certus_quartz_dust" }]
}
```

- **AE2 缺席**：条件不满足 → recipe 整份跳过，引用的旧 tag 永远不被解析，问题隐藏。
- **AE2 在场**：条件成立 → recipe 进入解析，但它引用 `#c:certus_quartz` /
  `#c:ores/certus_quartz`，而 AE2 26.3.2 提供的却是 `c:gems/certus_quartz` /
  `c:dusts/certus_quartz`（新 convention 布局）。`fabric-convention-tags-v2` 也不提供这两个旧 tag。

**这是两个 mod 的版本不匹配，与加载器无关**——纯 Fabric 环境下同样对不上，只是被条件
遮挡着没暴露。条件加载器本身工作完全正常（`all_mods_loaded: [ae2]` 正确求值为 true）。

### M.2 失败如何升级成致命错误

```text
HolderSetCodec.lookupTag            → DataResult.error("Missing tag: 'c:certus_quartz'")
RegistryLoadTask$PendingRegistration.loadFromResource
                                    →  getOrThrow() 抛异常
                                    →  catch (Exception) → Either.right(exception)   ← 此时仍只是"单条失败"
RegistryLoadTask.lambda$registerElements$2
                                    →  非 marker 异常 → loadingErrors.put(key, error)
RegistryLoadTask.registerElements   →  loadingErrors 非空 → ReportedException("Registry Loading")
Main.main                           →  "Failed to load datapacks, can't proceed with server load"
```

关键在 `lambda$registerElements$2`——它是**唯一**决定"这条失败是否让整份数据包中止"的地方：

```java
if (error == SKIPPED_CONDITIONAL_ELEMENT_MARKER)  log.debug("conditions not met");
else if (error != SKIPPED_ELEMENT_MARKER)         loadingErrors.put(key, error);  // ← 致命
```

### M.3 两条走不通的路（记录以免重犯）

1. **把缺失 tag 变成空集合**：在 `HolderSetCodec.lookupTag` 的 `orElseGet` 之后替换成
   `HolderSet.empty()`。能过 `Missing tag`，但立刻撞上 `ExtraCodecs` 的
   `List must have contents`——ingredient 的 codec 拒绝空集合。这条路走不通。

2. **布尔判断串行写**：第一版宽容方法里 `if (!isError()) return;` 后面又写
   `if (!isSuccess()) return;`。error 结果必然不是 success，于是永远在第二个判断就返回，
   宽容 0 命中。互斥判断不能串行写。

### M.4 最终解法：`injectMissingTagSkip`（第 7 个注入点）

在 `RegistryLoadTask.lambda$registerElements$2` 入口注入一次调用：

```java
// 原入口
private void lambda$registerElements$2(PendingRegistration reg, Exception error)
// 注入后等价于
private void lambda$registerElements$2(PendingRegistration reg, Exception error) {
    error = FabricDynamicRegistryBridge.downgradeMissingTag(error, reg);   // ← 新插入
    ...原有逻辑不变
}
```

`downgradeMissingTag` 的判定**只认 `c:` convention 命名空间**：

```java
// 异常链里出现 Missing tag: 'c:xxx' 或 #c:xxx
Pattern.compile("(?:Missing tag:?\\s*'?|#)(c:[a-z0-9_./-]+)")
```

命中则把异常替换成 `RegistryLoadTask.SKIPPED_ELEMENT_MARKER`（private static，反射取一次后缓存），
语义与"条件未满足"完全一致：**这条不加载，其余数据照常**。

`minecraft:` / `ae2:` / `techreborn:` 等私有命名空间的缺失**仍走原生报错**，
真实的数据错误不会被掩盖。

### M.5 实测日志

```text
[Worker-Main-3/WARN] [MCLoader/Dual/]: skipped ResourceKey[minecraft:recipe / techreborn:grinder/certus_quartz_dust]:
    missing convention tag c:certus_quartz (cross-loader tag layout mismatch)
[Worker-Main-3/WARN] [MCLoader/Dual/]: skipped ResourceKey[minecraft:recipe / techreborn:grinder/certus_quartz_dust_2]:
    missing convention tag c:ores/certus_quartz (cross-loader tag layout mismatch)
[Worker-Main-3/WARN] [MCLoader/Dual/]: skipped ResourceKey[minecraft:recipe / techreborn:industrial_grinder/certus_quartz_crystal_from_certus_quartz_ore_with_water]:
    missing convention tag c:ores/certus_quartz (cross-loader tag layout mismatch)

[DedicatedServer]: Preparing level "testworld"
[DedicatedServer]: Done (0.451s)! For help, type "help"
[MinecraftServer]: Server empty for 60 seconds, pausing

Failed to load datapacks / ReportedException 计数：0
```

**坑**：`firstConventionTag` 必须遍历整个 `cause` 链。外层包装异常
（`Failed to parse techreborn:grinder/xxx from pack techreborn`）不含 tag 名，
只读最外层 `getMessage()` 会显示 `<unknown>`。

### M.6 完整混合部署的最终状态

`mods/` 目录同时放置：

| 加载器 | mods |
| --- | --- |
| Fabric | `fabric-api-0.169.0+26.3.jar`（45 个 jar-in-jar 模块）、`RebornCore-6.2.2.jar`、`TechReborn-6.2.2.jar`（含 `team_reborn_energy`） |
| NeoForge | `appliedenergistics2-26.3.2-alpha.jar`、`guideme-26.3.7-alpha.jar`、`dual-neoforge-test.jar` |

运行结果：

```text
[MCLoader/Dual] Fabric discovered 46 mod(s): [... reborncore, techreborn, team_reborn_energy ...]
[MCLoader/Dual] mod set reconciled: ... bridged mod(s) are all present in Fabric Loader
        Applied Energistics 2 26.3.2-alpha (ae2)
        Dual NeoForge Test 1.0.0 (dual_neoforge_test)
        GuideME 26.3.7-alpha (guideme)
[techreborn/]: TechReborn setup done!
[NEOFORGE-MOD] dual_neoforge_test constructed
[DedicatedServer]: Preparing level "testworld"
[DedicatedServer]: Preparing spawn area: 100%
[DedicatedServer]: Done (0.451s)! For help, type "help"
```

两侧 mod 都能正常加载并工作，唯一缺失的是 TechReborn↔AE2 的**配方联动**
（3 条依赖 `c:certus_quartz` 的 recipe 被跳过）——这是 mod 版本本身对不上，
不是工具职责范围。

工具 ASM 注入点增至 **7 个**（Main.main / FMLLoader.create / CommonModLoader.begin /
RegistryDataLoader.load / RegistryLoadTask$PendingRegistration.loadFromResource /
RegistryLoadTask.lambda$registerElements$2 / BiomeModificationImpl putfield），
全部为加法，**未修改任何加载器、Mixin、mod 源码**。
