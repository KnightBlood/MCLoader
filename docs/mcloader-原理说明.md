# MCLoader 原理说明

> ⚠️ **本项目由 AI（大语言模型）实现，用途仅限「想法验证」（PoC），不适合生产环境。**
> 详见[项目性质说明](../README.md#关于本项目的性质)。

> 讲"为什么这样做"。要照着操作，看 [`mcloader-操作手册.md`](mcloader-操作手册.md)。
> 字节码叠加顺序的底层分析在 [`dual-loader-transform-pipeline.md`](dual-loader-transform-pipeline.md)。

---

## 目录

1. [它解决的到底是什么问题](#1-它解决的到底是什么问题)
2. [架构选型：为什么是"Fabric 桥接到 NeoForge"](#1b-架构选型为什么是fabric-桥接到-neoforge)
3. [三条主线](#2-三条主线)
4. [Fabric mod 进入运行时的五条通道](#3-fabric-mod-进入运行时的五条通道)
5. [双版本让位：为什么必须三层同时生效](#4-双版本让位为什么必须三层同时生效)
6. [内嵌库版本仲裁：Fabric Loader 为什么不处理](#5-内嵌库版本仲裁fabric-loader-为什么不处理)
7. [注入点重映射：为什么需要一张表](#6-注入点重映射为什么需要一张表)
8. [字节码兜底：给缺失方法补洞](#7-字节码兜底给缺失方法补洞)
9. [类加载器隔离与 TCCL](#8-类加载器隔离与-tccl)
10. [默认让位清单：为什么这些必须跳过](#9-默认让位清单为什么这些必须跳过)
11. [排查方法论](#10-排查方法论)
12. [踩坑记录（按类型归档）](#11-踩坑记录按类型归档)

---

## 1. 它解决的到底是什么问题

NeoForge 26.3 和 Fabric 26.3 面向**同一个 Minecraft 版本**，但两套加载器对"如何修改游戏"的假设完全不同：

| | NeoForge | Fabric |
|---|---|---|
| 改字节码的主手段 | **直接 patch**（AccessTransformer + 自带 patch） | **Mixin** |
| mod 元数据 | `META-INF/neoforge.mods.toml` | `fabric.mod.json` |
| 入口点 | `@Mod` 注解 + 事件总线 | `fabric.mod.json` 的 `entrypoints` |
| 依赖打包 | jarjar（`META-INF/jarjar/`） | jarjar（`META-INF/jars/`） |

要让 Fabric mod 跑在 NeoForge 上，必须补上四件事：

1. 让 NeoForge 的 mod 发现器**看见** Fabric mod
2. 让 Fabric 的类**进入** NeoForge 的类加载层
3. 让 Fabric 的 mixin / AW **注册进** NeoForge 的 Mixin 服务
4. 让两边**语义冲突**的地方有桥接

这四件事各有一个独立机制，缺一件就跑不起来。

---

## 1b. 架构选型：为什么是"Fabric 桥接到 NeoForge"

三种可能的架构，选 A 的理由：

| 方案 | 方向 | 谁承担适配成本 |
|---|---|---|
| **A. Fabric mod 跑在 NeoForge 上**（本项目） | 单向 | 加载器层（本项目） |
| B. NeoForge mod 跑在 Fabric 上 | 反向 | 加载器层 |
| C. 新写一个底层，两者都桥接到它 | 双向 | **所有 mod** |

### 为什么不反向（B）

**技术上的不对称**：NeoForge 对 Minecraft 是**构建期直接 patch**（AT + 官方 patch，
写进 `minecraft-client-patched.jar`），Fabric 是**运行期 Mixin 注入**。
Fabric 的类加载路径里没有承载 NeoForge patch 的位置，反向做等于要在 Fabric 里重建
一整套 patched jar。

反过来，Mixin 是运行时框架，NeoForge 自身已完整实现 `IMixinService`
（`net.neoforged.fml.loading.mixin`），且用的是与 Fabric **同一份** Mixin
（`0.17.5+mixin.0.8.7`）。顺着他已有的机制走，成本最低。

**生态分布**：需要桥接的 mod 集中在 Fabric 侧（Sodium / Iris / ModMenu / 各类优化与界面 mod），
NeoForge 侧是大型内容 mod（AE2 / TechReborn / Millénaire）。
"轻量 mod 去适配重量级 mod 所在的平台" 比反过来划算。

**实现依赖**：本工具需要挂进 NeoForge 的 **ClassProcessor 有向图**
（`ClassProcessorProvider`），才能让 Fabric mixin 与 NeoForge AT 在同一条串行链上有确定的
先后顺序。Fabric 没有等价的图结构。

### 为什么不新开底层（C）

1. **这是 API 兼容层，不是平台抽象层。** 差异不在"接口长得不一样"，而在**对同一个 Minecraft
   类做了不同的字节码改写**。新底层既不能撤销 NeoForge 的 patch，也不能凭空提供 Fabric 需要的
   注入点，最终还是要有人对齐字节码。
2. **会把成本推给所有 mod 作者。** 方案 C 要求 mod 针对新底层重新编译发布。
   方案 A 的承诺是 **mod 作者零改动**——这是唯一有意义的交付形式。
3. **需要同时重写两套加载器。** FML（ModLauncher + ClassProcessor 图 + jarjar）和
   Fabric Loader（Knot + 自己的 mod 发现 + jarjar）都是多年打磨的产物，重写两者是数人年级工程，
   且没有增量价值。
4. **本项目已经借用了现成的下层。** Minecraft 本身、Mixin、ASM、ModLauncher 就是那个
   "共同底层"。方案 A 直接站在这些既有基础设施上，不需要为"再造的那层"支付生态迁移成本。

### 选 A 的代价

| 代价 | 表现 | 对应机制 |
|---|---|---|
| 单向 | Fabric → NeoForge，反过来不行 | — |
| 绑定 NeoForge 版本 | 重映射表针对 26.3 逐个核对 | `mixin-injection-remap.properties` |
| 内嵌库冲突 | Fabric mod 自带一份 Fabric API 子模块 | `BundledLibArbiter` |
| 双版本 mod 共存 | 同 modid 两个加载器版本 | 三层让位（§4） |
| 跟随 patch 变化 | NeoForge 改字节码 → 一批 mixin 悬空 | 重映射表 + `mixinCollectErrors` 一次拿全清单 |

这五项代价都是"主从关系明确"的必然结果，所以各自有专门机制。

> **一句话**：Mixin 是运行时机制，能挂到任何加载器上；NeoForge 的 patch 是构建期产物，
> 无法反向塞进 Fabric。加上需桥接的 mod 集中在 Fabric 侧，单向桥接是唯一成本可控的方向。
> 新底层无法消除字节码差异，还要整个生态迁移，收益为负。

---

## 2. 三条主线

| 主线 | 负责的类 | 做的事 |
|---|---|---|
| **mod 发现** | `JarFabricModSource` → `DualLoaderBootstrap` | 读 `mods/` 里每个 jar 的 `fabric.mod.json`，递归展开 jar-in-jar，交给 FabricLoader 自己完成解析 / 冻结 / 入口点调用 |
| **类与字节码** | `FabricGameLayerInjector`、`FabricMixinConfigBridge`、`FabricAccessWidenerProcessor` | 把 Fabric jar 合并进 NeoForge 的 game layer 模块；把 Fabric 的 mixin 配置注册进 FML 的 Mixin 服务；施加 Fabric 的 access widener / classtweaker |
| **运行时桥接** | `dual/`、`ffapi/` 下各 `*Bridge` | 创造页签分页、blockstate 模型 codec、菜单、HUD、DFU `TaggedChoice`、流体、附魔、掉落表等 |

**它不做的**：不启动 Fabric 的 `MixinBootstrap`（会和 NeoForge 的 Mixin 服务抢全局状态）；不启动游戏；
不做 Fabric 的 datagen。

---

## 3. Fabric mod 进入运行时的五条通道

这是本项目**最核心的认知**：一个 Fabric mod 的类，能通过五条互相独立的路径进入 JVM。
**其中任何一条漏掉治理，都会产生"看起来在别处"的故障。**

| # | 通道 | 由谁扫描 | 治理机制 |
|---|---|---|---|
| 1 | **FabricLoader 的 mod 发现** | `fabric.modsFolder`（默认 `<gameDir>/mods`），**Fabric 自己扫** | `FabricModsStaging` 把目录换成暂存目录 |
| 2 | **NeoForge game layer 模块** | `FabricGameLayerInjector`，扫**原始 `mods/`** | 合并成一个 composite 模块 |
| 3 | **Fabric 的 mixin 配置** | `FabricMixinConfigBridge` | 注册进 FML 的 Mixin 服务 |
| 4 | **Fabric 的 AW / classtweaker** | `FabricAccessWidenerProcessor` | 转成 NeoForge 的 AW 条目 |
| 5 | **jarjar 内嵌库** | 通道 1 / 2 各自展开 | `BundledLibArbiter`（在 1、2 内部各调一次） |

### 为什么"通道 1 和通道 2"是两件事

直觉上"把 jar 加进模块"和"让 FabricLoader 看到 jar"应该是一回事，实际上完全独立：

```
FabricModsStaging   →  改 fabric.modsFolder，让 Fabric Loader 扫暂存目录
                       （暂存目录里的 jar 是我改写过的副本）

FabricGameLayerInjector  →  自己扫原始 mods/，把 jar 合并成 JPMS 模块加进 game layer
                             （这里如果直接用原 jar，就绕过了上面的改写）
```

**这个不对称直接造成过一次事故**：ModMenu 内嵌的 `fabric-key-mapping-api-v1-2.0.8`
在通道 1 被正确剔除，但通道 2 从原始 `mods/` 又解包了一遍，于是新版
`KeyMappingRegistryImpl` 被旧版盖掉，`MouseHandler` 的 mixin 调 `onScreenKey` 报
`NoSuchMethodError`。日志证据：

```
fabric.api._26._3 (composite(
  jar(.../mcloader-fabric-game-3902924293143238593/19-fabric-key-mapping-2.1.2.jar)   ← 通道 1（正确）
  jar(.../mcloader-fabric-game-10998927863079205965/1-fabric-key-mapping-2.0.8.jar)   ← 通道 2（旧版！）
))
```

两个不同随机 ID 的临时目录同时出现，就是"两条通道各解包了一次"的直接证据。

**结论：任何对 jar 内容的治理，都必须在所有展开点重复施加，不能只改一个入口。**

---

## 4. 双版本让位：为什么必须三层同时生效

**规则**：同一个 mod 同时有 Fabric 版和 NeoForge 版时，用 NeoForge 版，Fabric 版不桥接。

这条规则必须在下述三处同时生效，少一层就崩：

### 4.1 发现层 `JarFabricModSource`

先扫全目录的 `META-INF/neoforge.mods.toml` 拿到"原生 modid 集合"，命中就跳过 Fabric jar（含嵌套 jar）。

**两个细节**：

- 只认 `[[mods]]` 段的 `modId`。`[[dependencies.x]]` 里的 `modId` 是"依赖谁"，
  混进来会把被依赖的 mod 误判成原生，从而把真正需要桥接的 Fabric 版也跳掉。
- **扫描必须递归进 jarjar 内层**。有些 mod 的下载包是「包装器」（文件名带 `-standalone`），
  顶层只有 `META-INF/jarjar/metadata.json`，真正的 `neoforge.mods.toml` 在被它指着的内层 jar 里。
  FML 的 `JarInJarDependencyLocator` 会把内层解出来当独立 ModFile 加载，所以内层的 modid 也属于原生。
  只看顶层会把它判成"没有原生版"，于是同 modid 的 Fabric 版被桥接一遍 → **注册两次**。

### 4.2 类加载层 `FabricGameLayerInjector`

同一集合，不把被顶替的 jar 合进 game layer 模块。否则两边各导出一套同名包：

```
ResolutionException: Modules X and Y export package ... to module minecraft
```

### 4.3 FabricLoader 自身 `FabricModsStaging`

**最容易被忽略的一层**：Fabric Loader 的 mod 发现是**它自己扫目录**
（`fabric.modsFolder`，默认 `<gameDir>/mods`），完全不经过本工具的任何代码。

所以只在发现层和 game layer 去重是不够的——Fabric 仍然会看到同名 Fabric jar，
把它列进 mod 列表并实例化入口点，而它的类又因为 game layer 去重而根本没上 classpath：

```
IllegalStateException: Fabric entrypoints failed for Object: [avaritia: ..., cp_lib: ...]
```

**做法**：把真正要桥接的 jar 以硬链接（失败则退化为复制）汇集到独立目录
`<gameDir>/.mcloader/fabric-mods`，再把 `fabric.modsFolder` 指向它。
硬链接不复制字节，几乎零成本；NeoForge 侧完全不受影响，因为 FML 仍然扫原始 `mods/`。

---

## 5. 内嵌库版本仲裁：Fabric Loader 为什么不处理

### 5.1 问题的形状

Fabric mod 可以把依赖打进自己的 jar（`fabric.mod.json` 的 `jars` 字段，
实体在 `META-INF/jars/`）。纯 Fabric 环境下这没问题，因为那些库不会被别人带入。

**但 Fabric Loader 对这部分完全不仲裁**：

| 场景 | Loader 行为 |
|---|---|
| 两个 jar 声明同一 mod id | ✅ 报冲突 |
| 前提条件版本范围（`>= 2.0`） | ✅ 选满足的 |
| **`META-INF/jars/` 内嵌库** | ❌ **不仲裁** |

原因在 jarjar 的设计假设：内嵌库是"这个 mod 私有的依赖"，打包时应该已被展平去重。
实现上它按**文件名**判重——`fabric-api-base-2.0.6.jar` 和 `fabric-api-base-2.1.1.jar`
被视为**不同模块而共存**。

双加载器环境里，同一个库会出现四份：

```
主 Fabric API 大包    → fabric-api-base 2.1.1
ModMenu 21.0.3       → 内嵌 fabric-api-base 2.0.6
Sodium 0.9.4         → 内嵌 fabric-api-base 2.0.6
Iris 1.12.3          → 内嵌 fabric-api-base 2.0.6
```

**旧的那份抢先定义类**，主环境代码调用新版 API 就 `NoSuchMethodError`。

### 5.2 实测的崩溃链

```
ServerPlayerEvents.<clinit>
  → EventFactory.create(Class)
  → NoSuchMethodError
```

因为 2.0.6 的 `EventFactory` 方法表只有：

```
createArrayBacked(Class, Function)
createArrayBacked(Class, T, Function)
createWithPhases(Class, Function, Identifier...)
getHandlerName / isProfilingEnabled / invalidate
```

**没有 `create(Class)`、没有 `create(Class, Behavior)`、没有 `invoker`、没有 `invokerUntil`。**

于是 `fabric-data-attachment-api-v1` 的初始化器直接失败，客户端起不来。

### 5.3 `BundledLibArbiter` 的仲裁规则

对每个内嵌 jar：解析文件名得到 模块名 + 版本，与主环境（扫 `mods/` 里所有 jar 及其内嵌）比：

| 情况 | 处理 | 理由 |
|---|---|---|
| 主环境版本**更高** | 剔除内嵌那份 | 主环境是"平台"，应该由它提供 |
| 主环境**没有**此模块 | 保留 | 如 `placeholder-api` 不在 Fabric API 里 |
| 内嵌版本不低 | 保留 | 可能是 mod 需要的更新版本 |

实现要点：返回**改写后的 jar 字节**而不是原地改文件。调用方决定写哪里——
暂存目录用改写版，`mods/` 里原文件不动，NeoForge 侧完全不受影响。

### 5.4 必须在所有展开点施加（呼应 §3）

`BundledLibArbiter` 被调用两次：

```java
// 通道 1：Fabric Loader 的暂存目录
FabricModsStaging.prepare() → BundledLibArbiter.arbitrate()

// 通道 2：NeoForge game layer 模块注入
FabricGameLayerInjector.fabricJarPaths() → BundledLibArbiter.arbitrate()
```

**只做通道 1 的后果**已写在 §3 末尾——这是 dual160 那次崩溃的直接原因。

### 5.5 `FabricModsStaging` 里一个隐蔽的逻辑漏洞

原实现：

```java
var nativeIds = scanNativeModIds(modsDir);
if (nativeIds.isEmpty()) {
    return modsDir;        // ← 直接返回，不做任何仲裁
}
```

看起来合理（"没有需要让位的 jar 就不用建暂存目录"），实际上把两件独立的事绑在了一起：

- **有没有被 NeoForge 原生版顶替的 jar**（`nativeIds` 非空）
- **内嵌库要不要仲裁**（与原生版无关）

ModMenu 恰好没有 NeoForge 原生版，于是 `nativeIds.isEmpty()` 为真，
**整个仲裁逻辑被跳过**。修正后两个条件独立检查。

> 教训：**把两个独立条件用 `&&` 或早返回绑在一起时，要想清楚它们的语义是否真的相关。**

---

## 6. 注入点重映射：为什么需要一张表

### 6.1 NeoForge 的 patch 方式让 mixin 失效

NeoForge 26.3 对 Minecraft 做了**大量直接字节码 patch**（不是通过 mixin）。
Fabric mixin 的 `@At` 目标经常因此失效——典型情形是某个"标记调用"被 NeoForge 删除了，
但**语义等价的位置仍然存在**。

例如 Fabric 想在 `Entity.updateSwimming()` 里插一段，原来锚定某次
`FluidState.is(TagKey)` 调用；NeoForge 把整段换成了 `jumpInFluid(FluidType)`，
那个调用点根本不存在了。

### 6.2 为什么不能简单禁用

禁用整个 mixin 会丢掉它承载的**全部功能**（可能那个 mixin 除了这个注入点还有别的）。
正确做法是把注入点搬到语义等价的位置。

`runtime/mixin-injection-remap.properties` 就是这个映射的事实来源，**101 条规则**。

格式（键 = `全限定mixin类名#handler方法名`）：

```properties
# 位置类
net.fabricmc...BootstrapMixin#afterInitialize=RETURN
# 调用类
net.fabricmc...FooMixin#bar=INVOKE:Lnet/minecraft/Foo;baz()V
# 字段类
net.fabricmc...FooMixin#baz=FIELD:Lowner;name:Ldesc;
# 无法改挂时显式放弃（必须写理由）
net.fabricmc...FluidMixin#x=DROP:NeoForge 删除了唯一的锚点，其语义已由 getMaxHeightFluidType 原生承担
```

统计构成：

| 类型 | 条数 |
|---|---|
| `DROP`（显式放弃，必须写理由） | 50 |
| `METHOD` | 14 |
| `DROP_METHOD` | 13 |
| `INVOKE` | 10 |
| `HANDLER_DESC` | 7 |
| `NEW` | 2 |
| `INVOKE_SLICE` | 2 |
| `RETURN` | 1 |
| `HEAD` | 1 |
| `SHADOW_RENAME` | 1 |
| **合计** | **101** |

### 6.3 为什么必须随 jar 分发

**这张表曾经是必填启动参数**（`-Dmcloader.mixinRemap=<file>`）。漏传、路径写错、
换机器忘配，都会**静默退化成空表**：

```
101 条改挂全部失效
→ Fabric mixin 大量悬空
→ 症状散落在各处，且不报错
```

归因成本极高，所以现在打包进 jar（`/mcloader-injection-remap.properties`），
运行时按「`-D` 覆盖 > jar 内置」两级回落，日志区分来源：

```
injection remap loaded from jar: 98 rule(s)
injection remap loaded from file: 98 rule(s)
```

> 规则条数服务端 98 / 客户端 101，差异来自部分规则只对客户端生效。

### 6.4 两处读取必须同源

表的读取出现在两个地方：

- `ToolAgent.loadInjectionRemap` —— 给统计和诊断用
- `MixinClassNodeBridge.load` —— 真正做 `@At` 改写用

**如果两者来源不一致，会出现"日志说加载了 N 条、实际改写用空表"的诡异现象**
（排查时会以为规则没生效）。所以两处共用一个优先级实现。

---

## 7. 字节码兜底：给缺失方法补洞

### 7.1 为什么仲裁之后还需要兜底

`BundledLibArbiter` 剔除了内嵌旧库，但实测仍有旧版 `EventFactory` 进入 classpath
（多份副本、不同加载器、缓存等）。**追每一条路径的成本远高于直接补方法。**

`EventFactory.create(Class)` 的语义极其简单：

```java
public static <T> Event<T> create(Class<T> type) {
    return create(type, Behavior.INVOKE_ALL);
}
```

而 2.0.6 里 `createArrayBacked(Class, Function<T[], T>)` 是存在的，所以可以自洽地补出来。

### 7.2 实现

`ToolAgent.injectEventFactoryCreateCompat` 在 `EventFactory` 被 `defineClass` 时检查方法表，
**缺什么补什么，已有的原样保留**。补齐的 5 个方法：

| 方法 | 语义 |
|---|---|
| `create(Class)` | INVOKE_ALL |
| `create(Class, Behavior)` | 按 `behavior.name()` 分派 |
| `create(Class, Behavior, ExceptionHandling)` | 同上 |
| `invoker(Class, Behavior, ExceptionHandling)` | 同上 |
| `invokerUntil(Class, Object, ExceptionHandling)` | 遇返回值 ≠ passValue 即停 |

全部委托给 app classloader 上的 `EventFactoryCreateCompat`，
它用**旧版自带的** `createArrayBacked` + `java.lang.reflect.Proxy` 实现等价语义。

### 7.3 这条路上踩的 5 个坑

按发生顺序，全部是我自己的实现 bug：

| # | 症状 | 根因 | 修法 |
|---|---|---|---|
| 1 | `NoSuchMethodError: EventFactoryCreateCompat.create` | 注入的字节码按 `(Class)Event` 委托，helper 实际是 `(Class)Object` | 描述符改成 `(Ljava/lang/Class;)Ljava/lang/Object;` + `CHECKCAST Event` |
| 2 | `VerifyError: Bad local variable type` @ `aload_3` | 生成 ALOAD 时**逐字符**扫描述符，`Ljava/lang/Class;` 里的字母被当成基本类型，槽位算错 | 遇 `L` 跳到 `;`，按参数整体推进 |
| 3 | `ClassNotFoundException: EventFactory` | helper 由 app loader 加载，`EventFactory` 在 TRANSFORMER loader，`getClassLoader()` 看不到 | 用 **TCCL**（modloading 阶段指向 TRANSFORMER） |
| 4 | `NPE: BuiltInBlockModelsCallback.createBlockModels` | 监听器数组为空时 invoker 返回 `null`，调用方直接调它 | 空数组也返回代理（空实现） |
| 5 | `NPE: Boolean.booleanValue() ... return value is null` | 监听器方法返回**基本类型**时返回 `null`，自动拆箱 NPE | `defaultValue(returnType)` 按类型给 `false` / `0` / … |

> **教训**：字节码注入的验证成本很高，每个描述符、每个槽位都要按 JVMS 规范算，
> 不能靠"看起来对"。

---

## 8. 类加载器隔离与 TCCL

### 8.1 三层加载器

```
Bootstrap / Platform
  └─ AppClassLoader            ← 工具 jar 的普通类在这里
       └─ TRANSFORMER          ← Fabric API（fabric.api._26._3 模块）、游戏类
```

`ToolAgent` 注入的字节码属于 TRANSFORMER 层，而 `EventFactoryCreateCompat`
在 App 层。App 层**看不到**子加载器里的类。

所以 helper 里不能写：

```java
Class.forName("net.fabricmc.fabric.api.event.EventFactory")   // 用 App loader → CNFE
```

必须用 TCCL：

```java
var loader = Thread.currentThread().getContextClassLoader();  // modloading 阶段 = TRANSFORMER
Class.forName("net.fabricmc.fabric.api.event.EventFactory", true, loader);
```

### 8.2 类型同一性问题

跨加载器传对象时，**同名类如果不是同一个 `Class` 实例，`cast` 就会失败**。

典型场景：DFU（`com.mojang.datafixers`）在 App loader 上，Mixin 够不到。
Fabric 的 `TaggedChoiceExtension` 由 TRANSFORMER 定义，App loader 上的 DFU 类
永远无法实现它（`ModuleClassLoader.loadClass` 按 packageLookup 委托，
Fabric 包名永远由 Fabric 模块自己加载）。

**解决办法**是"桥接口放中立包"：

- 工具定义 `dev.mcloader.compat.dual.bridge.TaggedChoiceExtension`（**没有任何模块占用的包**）
- 由 app classpath 提供，TRANSFORMER 与 App loader 都能看到**同一个** `Class`
- 把 Fabric 侧引用与 DFU 侧实现都改写到桥接口上 → 类型同一性成立

同类的还有 `EventFactoryCreateCompat`：放在 `dev.mcloader.compat.dual.bridge` 包
（同样无模块占用），两边都看得到。

> **规则**：任何需要跨加载器共享的类型，都必须放在**没有模块声明占用**的包里，
> 由 app classpath 提供。

---

## 9. 默认让位清单：为什么这些必须跳过

`FabricMixinConfigBridge.DEFAULT_DISABLED_MIXIN_CLASSES` 里这几类**永远跳过**：

| 类 | 原因 |
|---|---|
| `CreativeModeInventoryScreenMixin` / `CreativeModeTabsMixin` / `CreativeModeTabAccessor` | NeoForge 自带创造页分页，两套并存会让第 2 页的 mod 页签被判"不可见"（渲染被 cancel、点不动）。改由工具自带的 `mcloader-ffapi-creativetab.mixins.json` 把实现补到 NeoForge 的 `pages` 上 |
| `BlockStateModelUnbakedMixin` | 它把 `BlockStateModel.Unbaked.CODEC` 整个换成只认 `fabric:type` 的 codec，绕过 NeoForge 的 `type` 分发 → AE2 的 blockstate 全部解析失败（紫黑格）。改由 `FabricBlockStateModelCodecBridge` 串一层 |
| `ModelProviderMixin` 等 3 个 | `fabric-data-generation-api-v1` 的客户端 mixin，只服务 `runDatagen`。26.3 重构了 `ModelProvider`，注入点扫到 0 处 → 客户端起不来 |

**共同模式**：不是"这个 mixin 有 bug"，而是"它的**做法**和 NeoForge 的机制互斥"。
遇到同类情况，正确做法不是禁掉了事，而是**用替代实现补回它的意图**。

---

## 10. 排查方法论

**比任何单条规则都重要。**

1. **先查源码，再动运行时。** 遇到注入点/接口冲突，先看 `vendor/ffapi`
   （ForgifiedFabricAPI 的成熟实现）和 `vendor/fabric-api` 原始实现，优先对齐 FFAPI 的做法。
   （`vendor/` 不入版本库，需要先 `bash scripts/fetch-vendor.sh all` 拉下来）

2. **对照实验是唯一可靠的归因手段。** 任何"是不是我们这层的问题"，都跑一次
   `plain-run.sh` 或 `cdb-plain.py`。同一个错误在纯 NeoForge 下也出现，就不是本层的问题。

3. **不要动不动就 DROP。** 禁用某个 mixin / AW 之前，先查谁引用它，并提供桥接或替代方案
   （`CreativeModeTabAccessor` 被跳过，但创造页签能力由工具自带的 mixin 补回来，就是范例）。

4. **一次只改一件事，然后跑一次完整启动。** 手工拼 java 命令行容易漏参数，一律走脚本。

5. **"最后一条日志"不等于"卡住的位置"。** 渲染线程的日志有缓冲，真正的阻塞点可能在下一行
   （AE2 线缆那次、OpenAL 那次都是这个坑）。判断卡死要看**调用栈**或**对比成功运行的后续日志**，
   不要只看 `tail`。

6. **调试探针本身会骗人。** 写诊断 mixin 时注意四件事：
   - `require = 0` 会让注入点写错也静默跳过（debug 期先去掉）
   - 目标方法可能不存在（`EventFactory` 只有编译期常量，**没有 `<clinit>`**）
   - 同名方法有重载时必须写完整描述符（`collectParts` 有 3 参/6 参两个版本）
   - 为了防刷屏加的过滤条件，可能正好滤掉要找的那种情况（跳过 `air` 就漏掉了
     `pos=0,0,0` 这条决定性线索）

7. **用 `javap -c` 读调用签名，别用字节窗口 grep。** 常量池的顺序和代码位置不一致，
   截一段字节去匹配会读错重载。

8. **同一个逻辑有多个入口时，逐个确认。** §3 的五条通道就是教训：修了一条不等于修了全部。

---

## 11. 踩坑记录（按类型归档）

### 11.1 归因错误（最容易浪费时间的）

| 现象 | 误判 | 真相 |
|---|---|---|
| 客户端启动到某点静默卡死，最后一条日志是 `MaterialBaker: Missing texture references` | 以为是模型烘焙卡住 | **OpenAL 打开音频设备**卡住。`MaterialBaker` 的警告只是恰好成了最后一条日志。判定依据：成功的运行紧接着会有 `OpenAL initialized on device ...` + `Sound engine started`，卡死的运行永远等不到 |
| 启动慢 | 以为是兼容层开销 | JEI 建 Lucene 索引 **22.8s**（在 Render thread 同步执行）+ 模型烘焙 ~30s。**我们这层工具 < 3s** |

**方法论**：`MaterialBaker` 那个坑让我误判了好几轮，浪费了"加 8G 内存"、"禁用一堆 mixin"
等实验。识别手法是**对比成功运行与失败运行的后续日志**，而不是猜最后一条日志的含义。

### 11.2 字节码/签名类

| 坑 | 说明 |
|---|---|
| 字节窗口 grep 读错重载 | 常量池顺序 ≠ 代码位置。`ModelBlockRenderer` 明明调的是 6 参 `collectParts`，截 130 字节匹配却读成 3 参，导致在一个错误结论上耗了很久。**用 `javap -p -c` 看完整反汇编** |
| 描述符参数槽逐字符扫 | `Ljava/lang/Class;` 里的 `l`、`a` 等字符会被误判成基本类型 → 槽位错 → `VerifyError` |
| `@Mixin` 目标方法不存在 | `EventFactory` 只有编译期常量，**没有 `<clinit>`**。挂 `<clinit>` 会 `InvalidInjectionException` 直接崩 |

### 11.3 类加载器类

| 坑 | 说明 |
|---|---|
| app loader 找不到子加载器的类 | 用 TCCL，不要用 `getClassLoader()` |
| 跨加载器 cast 失败 | 共享类型必须放无模块占用的包，由 app classpath 提供 |
| 同名类多份实例 | 静态状态不共享。`EventFactory` 的旧版/新版就是两个不同的 `Class` |

### 11.4 Fabric Indigo 丢世界上下文（AE2 线缆不可见）

**症状**：方块动态几何整块不可见，无紫黑格、无报错、日志干净。

**根因**：`FabricBlockStateModel.emitQuads()` 的参数里有 `level` / `pos` / `state`，
但方法体第 102 行只写了：

```java
((BlockStateModel) this).collectParts(random, parts);   // 只传 random！
```

而 NeoForge 26.3 的 `DynamicBlockStateModel` 把 3 参版本实现成"用空世界转发"：

```java
default void collectParts(RandomSource random, List<...> parts) {
    collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO, Blocks.AIR.defaultBlockState(), random, parts);
}
```

AE2 的 `CableBusModel.collectParts` 第一句就是
`level.getModelData(pos).get(CableBusRenderState.PROPERTY)`，拿到 `EMPTY` 必然返回 null：

```java
if (renderState == null) return;      // 一个几何都不生成
```

**调用链**（实测栈）：

```
CableBusModel.collectParts
  ← DynamicBlockStateModel.collectParts(DynamicBlockStateModel.java:26)
  ← FabricBlockStateModel.emitQuads(FabricBlockStateModel.java:102)      ← 这里丢的
  ← AltModelBlockRendererImpl.tesselateBlock
  ← SectionCompiler.redirect$znh000$fabric-renderer-api-v1$tesselateBlockProxy
```

`SectionCompiler.tesselateBlock` 被 fabric-renderer-api 的 `@Redirect` 换成了 Indigo 的
`AltModelBlockRendererImpl`，绕开了原版 `ModelBlockRenderer.tesselateBlock`
（后者正确调 6 参版本，字节码已验证）。

**这就是纯 NeoForge 正常的全部原因**——没有 Indigo 接管。

**修复**：`FabricBlockStateModelContextMixin` 用 `@WrapOperation` 精确替换那一处调用：

```java
model.collectParts(level, pos, state, random, parts);
```

修复前后对比（探针数据）：

| | pos | state | level | renderState |
|---|---|---|---|---|
| 前 | `0,0,0` | `minecraft:air` | 空 | **NULL** |
| 后 | `{-63,65,-124}` | `CableBusBlock[cable_bus]` | `RenderSectionRegion` | **CableBusRenderState** |

> 注意 mixin 类是 interface mixin，handler 必须是 `default` 方法（接口的 default 方法不能注入 static handler）。

### 11.5 环境类（不是本层的锅）

| 问题 | 真相 | 处理 |
|---|---|---|
| `jstack` attach 不上（`-1073740972`） | JVM 进不了 safepoint，主线程在 native 里 | 看 CDB / 安全软件日志，不是 Java 栈 |
| 字体加载阶段原生崩溃 `0xC0000005` | 纯 NeoForge 基线也一样 | CDB 的 `sxi av` 跳过 first-chance 违例 |
| Sodium 用核显（OpenGL 3.3） | 双显卡机器上 Java 默认节能模式 | `GpuPreference=2` 注册表 |
| `%TEMP%` 堆积 1200+ 目录 | `deleteOnExit()` 在 `taskkill` 下不执行 | 启动时自动清理 |

---

## 附录：与 `dual-loader-transform-pipeline.md` 的分工

| 文档 | 回答什么 |
|---|---|
| **本文** | 为什么这样设计、每条规则的依据、踩过什么坑 |
| **操作手册** | 我要敲什么命令、看到什么算正常 |
| **pipeline 文档** | NeoForge 26.3 的 ClassProcessor 拓扑排序、AT/Mixin 的串行叠加顺序、规范叠加序的源码级论证 |
