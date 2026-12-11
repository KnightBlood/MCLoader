# MCLoader

> ## ⚠️ 重要声明
>
> **本项目由 AI（大语言模型）实现，用途仅限「想法验证」（Proof of Concept）。**
>
> 它是一个**技术可行性验证**：证明"在 NeoForge 26.3 上运行 Fabric mod"这条路能走通，
> 以及走通需要付出哪些代价。**不适合**直接用于生产环境或日常游戏。
>
> 具体含义：
>
> | 方面 | 说明 |
> |---|---|
> | **代码来源** | 全部代码由 AI 生成，经人工审阅与实测验证。设计意图、架构决策、取舍判断由人提出；具体实现、调试、文档由 AI 完成 |
> | **验证程度** | 只在**单机、有限 mod 组合**下验证过。没有做全量 mod 兼容测试，没有做多人服务器长期运行测试 |
> | **维护状态** | 无维护承诺。作者不保证跟进 NeoForge/Fabric 的版本更新 |
> | **可靠性** | 存在未经充分测试的边界情况。文中标注"已验证"的部分是有实测证据的，未标注的部分属于"按源码推导，未实测" |
> | **使用风险** | 自行承担。涉及字节码注入、类加载器隔离、JPMS 模块系统等底层操作，问题表现可能非常隐晦 |
>
> **如果你的目标是稳定地玩 mod，请使用官方加载器。** 本项目存在的意义是记录一条
> 此前少有人走通的路，以及这条路上的坑。

---

**在 NeoForge 26.3 上运行 Fabric mod 的启动期兼容层。**

一个 `-javaagent` 工具，让 Fabric 生态的 mod 与 NeoForge 生态的 mod 在同一个游戏实例里共存。
不是 mod，不进 `mods/`，不产生 `ModContainer`，不参与 NeoForge 的依赖解析。

```
java -javaagent:mcloader-compat-tool.jar -Dmcloader.dual=true ... net.neoforged.fml.startup.Client
```

> 状态：**实验性 / PoC**。面向 Minecraft 26.3 / NeoForge 26.3.0.119，已在 AE2 / Re-Avaritia /
> TechReborn / RebornCore / Millénaire / JEI / GuideME / ModMenu / Sodium / Iris 的混合部署下
> 通过客户端进世界与服务端 `Done (` 验证。**未做全量 mod 兼容性保证。**

---

## 目录

- [关于本项目的性质](#关于本项目的性质)
- [它解决什么问题](#它解决什么问题)
- [架构选型：为什么是"Fabric 桥接到 NeoForge"](#架构选型为什么是fabric-桥接到-neoforge)
- [为什么不用现成方案](#为什么不用现成方案)
- [工作原理](#工作原理)
- [实现逻辑](#实现逻辑)
- [参考的项目](#参考的项目)
- [构建与运行](#构建与运行)
- [已知限制](#已知限制)
- [贡献](#贡献)
- [许可证](#许可证)
- [仓库说明](#仓库说明)

---

## 关于本项目的性质

### 这是 AI 实现的 PoC

本项目由一个 AI 编程助手在人类指导下完成。分工大致是：

| 环节 | 由谁主导 |
|---|---|
| 目标设定（"让 Fabric mod 跑在 NeoForge 上"） | 人 |
| 架构选型（单向桥接 / 不重写 Fabric API / 走 SPI 而不是 fork） | 人提出方向，AI 补充论证与反例 |
| 具体实现（13.9k 行 Java、67 个源文件） | AI |
| 调试（本文档里所有"踩坑记录"） | AI 试错 + 人判断方向 |
| 实测验证（跑客户端 / 服务端 / 混合 mod 部署） | 人操作，AI 分析日志 |
| 文档 | AI |

**为什么要明确标注这一点**：

1. **AI 生成的代码在"能跑通"和"足够健壮"之间有巨大差距。** 本项目的实现是**针对具体
   故障逐个修出来的**——每次都是"观察到某个症状 → 定位 → 改 → 重跑"。这种模式下容易产生
   「恰好对这个 mod 组合有效」的脆弱实现，缺少系统性的边界覆盖。
2. **调试过程中多次出现"自己的实现 bug 伪装成上游问题"的情况。** 例如 `EventFactory` 兜底
   那一段，连续踩了 5 个自己的 bug（描述符写错、字节码槽位算错、类加载器选错、空数组返回
   null、基本类型返回 null），每一个都表现为"上游 API 有问题"。人类工程师可能更早识别出
   这是实现问题而不是设计问题。
3. **PoC 的验证标准是"这条路能走通"，不是"这个软件能用"。** 本项目达到的是前者。

### 因此本项目的价值在于

- **记录可行性**：证明双加载器共存这件事在 26.3 上做得成
- **记录代价**：五条通道、三层让位、内嵌库仲裁、101 条注入点重映射——这些是"要付出什么"
  的具体答案
- **记录坑**：文档里的「踩坑记录」比代码本身更有复用价值
- **作为起点**：如果有人要把它做成生产级项目，本文档指出了所有需要加固的地方

### 不建议的用法

| 不要 | 原因 |
|---|---|
| 用它开长期存档 | 无维护承诺，NeoForge 升级后大概率失效 |
| 用它跑服务器 | 未做多人并发与长期运行测试 |
| 当作"Fabric mod 兼容层"的成熟方案推荐给别人 | 它的定位是 PoC，不是产品 |
| 直接抄代码进生产项目 | 实现是按故障驱动迭代出来的，缺少系统性设计评审 |

### 如果要用它

先读 [`docs/mcloader-原理说明.md`](docs/mcloader-原理说明.md) 的 §10「排查方法论」和
§11「踩坑记录」——这两节是"遇到问题怎么定位"的浓缩，比代码更能帮你判断是否该继续。

---

## 它解决什么问题

Minecraft 26.3 同时有 NeoForge 和 Fabric 两套加载器，它们面向**同一个游戏版本**，
但对"如何修改游戏"的假设完全不同：

| | NeoForge | Fabric |
|---|---|---|
| 改字节码的主手段 | **直接 patch**（AccessTransformer + 自带 patch） | **Mixin** |
| mod 元数据 | `META-INF/neoforge.mods.toml` | `fabric.mod.json` |
| 入口点 | `@Mod` 注解 + 事件总线 | `entrypoints` 字段 |
| 依赖打包 | jarjar（`META-INF/jarjar/`） | jarjar（`META-INF/jars/`） |

结果是：装了 NeoForge，就用不了 Fabric mod；反之亦然。而很多实用 mod（Sodium、Iris、
ModMenu、大量优化/界面类 mod）只有 Fabric 版，或者其 Fabric 版更新更快。

**MCLoader 的目标**：让两边的 mod 在同一个实例里工作，且**不需要 mod 作者改代码**。

这四件事必须都做到，缺一件就跑不起来：

1. 让 NeoForge 的 mod 发现器**看见** Fabric mod
2. 让 Fabric 的类**进入** NeoForge 的类加载层
3. 让 Fabric 的 mixin / access widener **注册进** NeoForge 的 Mixin 服务
4. 让两边**语义冲突**的地方有桥接

---

## 架构选型：为什么是"Fabric 桥接到 NeoForge"

这是本项目最重要的一个决定。三种可能的架构：

| 方案 | 方向 | 谁承担适配成本 |
|---|---|---|
| **A. Fabric mod 跑在 NeoForge 上**（本项目） | 单向，主从明确 | **加载器层**（本项目） |
| B. NeoForge mod 跑在 Fabric 上 | 反向 | 加载器层 |
| C. 新写一个底层，把两者都桥接到它上面 | 双向 | **所有 mod** |

下面逐条说明为什么选 A。

### 为什么不反过来（B：NeoForge mod 桥接到 Fabric）

**1. 两边的"改字节码"手段权重完全不同，反向不成立。**

| | NeoForge | Fabric |
|---|---|---|
| 主手段 | **直接 patch** Minecraft（AT + 官方 patch） | **Mixin** 在运行时注入 |
| patch 规模 | 大量（26.3 尤其多） | 无 |
| 对宿主要求 | 需要能承载这些 patch | 需要完整的 Mixin 服务 |

Fabric 的类加载路径里**没有承载 NeoForge patch 的位置**——那些 patch 是在构建期写进
`minecraft-client-patched.jar` 的。要让 NeoForge mod 跑在 Fabric 上，等于要在 Fabric 里
重建一整套 NeoForge 的 patched jar，工作量远大于反向。

反过来，Mixin 是**运行时注入框架**，任何能定义类加载器的地方都能挂——
NeoForge 自身就完整实现了 `IMixinService`（`net.neoforged.fml.loading.mixin`），
且用的是与 Fabric **同一份** Mixin（`0.17.5+mixin.0.8.7`）。所以"把 Mixin 挂到 NeoForge 上"
是顺着对方已有的机制走，成本最低。

**2. 生态的分布决定了方向。**

需要桥接的 mod 大量集中在 Fabric 侧——优化类（Sodium、Iris）、界面类（ModMenu）、
以及更新更快的工具类 mod。NeoForge 侧则是大型内容 mod（AE2、TechReborn、Millénaire）。
"让少量轻量 mod 去适配少量重量级 mod 所在的平台"比反过来划算得多。

**3. 本项目的实现深度也依赖这个方向。**

工具本身需要挂进 NeoForge 的 **ClassProcessor 有向图**（`ClassProcessorProvider`），
才能让 Fabric 的 mixin 与 NeoForge 的 AT 在同一条串行改字节码的链上有确定的先后顺序。
Fabric 没有等价的图结构，反向做需要先造一套。

### 为什么不新开一个底层（C：两者都桥接到新底层）

这是最"干净"的设想，但在 Minecraft 生态里不可行，原因有三层：

**1. 这是 API 兼容层，不是平台抽象层。**

NeoForge 和 Fabric 的差异不在"调用接口长得不一样"，而在**对同一个 Minecraft 类做了不同的
字节码改写**。新底层无法消解这个差异——它既不能撤销 NeoForge 的 patch，也不能凭空提供
Fabric 需要的注入点。最终还是要有人去对齐字节码，等于把 A/A' 的工作藏进新底层。

**2. 它会把适配成本推给所有 mod 作者。**

方案 C 要成立，mod 必须针对"新底层"重新编译、重新发布。这意味着生态里成千上万个 mod
全部要改。而方案 A 的承诺是**mod 作者零改动**——这是本项目唯一有意义的交付形式。

**3. 需要同时重写两套加载器。**

NeoForge 的 FML（ModLauncher + ClassProcessor 图 + jarjar）和 Fabric 的 Loader
（Knot + 自己的 mod 发现 + jarjar）都是各自打磨多年的产物。方案 C 需要把两者都重新实现
一遍，还要保证各自生态的 mod 在其上行为一致——这是数人年级别的工程，且没有增量价值。

**4. 本项目实际上已经"借用"了现成的下层。**

Minecraft 本身、Mixin、ASM、ModLauncher 就是那个"共同底层"。方案 A 是**直接站在这些
既有基础设施上**，而不是再造一层——差别在于不需要为"再造的那层"支付生态迁移成本。

### 选 A 的代价（诚实说明）

任何选择都有代价，这个方向的代价是：

| 代价 | 表现 |
|---|---|
| **单向** | Fabric mod 能跑在 NeoForge 上；反过来不行 |
| **绑定 NeoForge 版本** | 注入点重映射表是针对 26.3 的 NeoForge patch 逐个核对的，换版本要重做 |
| **必须处理内嵌库冲突** | Fabric mod 把自己依赖的 Fabric API 子模块打进 jar，而 NeoForge 侧已有一份 → 必须做版本仲裁 |
| **必须处理双版本 mod** | 同一个 mod 两个加载器版本共存时，要有一套让位规则 |
| **跟随 NeoForge 的 patch 变化** | NeoForge 每次改动 Minecraft 字节码，都可能导致一批 Fabric mixin 悬空 |

这五项代价，本质上都是"主从关系明确"带来的必然结果——这也是为什么它们各自都有专门的机制
（`FabricModsStaging` / `BundledLibArbiter` / 注入点重映射表）。

### 一句话总结

> **选 A 是因为：Mixin 是运行时机制，能挂到任何加载器上；而 NeoForge 的 patch 是构建期产物，
> 无法反向塞进 Fabric。加上需要桥接的 mod 集中在 Fabric 侧，单向桥接是唯一成本可控的方向。
> 新底层不仅无法消除字节码差异，还要整个生态迁移，收益为负。**

---

## 为什么不用现成方案

有三个相关项目，思路各不相同：

| 项目 | 做法 | 与本案的区别 |
|---|---|---|
| **[Sinytra Connector](https://github.com/Sinytra/Connector)** | 在 NeoForge 上加载 Fabric mod，配套 **ForgifiedFabricAPI** 提供 Fabric API 的 NeoForge 实现 | Connector 面向 1.20.x 等版本，把 Fabric API **重写**为 NeoForge mod 形态。本案面向 26.3，且选择**直接复用原版 Fabric API jar**，不重写 |
| **[ForgifiedFabricAPI](https://github.com/Sinytra/ForgifiedFabricAPI)** | Fabric API 的 NeoForge 移植 | 本案把它当作**实现参考**（见下文），而不是直接依赖 |
| **[Sinytra ForgifiedFabricLoader](https://github.com/Sinytra/ForgifiedFabricLoader)** | 在 FML 之上实现 Fabric Loader API，让 NeoForge mod 能读 Fabric 的信息 | 方向相反：它让 NeoForge mod 用 Fabric API；本案让 Fabric mod 跑在 NeoForge 上。且它明确**不支持加载 Fabric mod、不支持 mod initializer** |

**本项目的取舍**：

- **不重写 Fabric API**。直接读取 `mods/` 里的原版 `fabric-api-*.jar`，把它内嵌的 45 个子模块
  解出来注册进 NeoForge 的 game layer 模块。好处是 Fabric API 升级只需换 jar。
- **不做版本翻译层**。26.3 的 NeoForge 与 Fabric 共用同一份官方映射（命名空间统一），
  所以不需要 Connector 那种中间映射表。
- **只做启动期注入**。不用改 NeoForge 或 Fabric 的源码，以 `-javaagent` 形式挂载，
  卸载即恢复原状。

---

## 工作原理

### Fabric mod 进入运行时的五条通道

这是本项目最核心的认知：一个 Fabric mod 的类，能通过**五条互相独立**的路径进入 JVM。
任何一条漏掉治理，都会产生"看起来在别处"的故障。

| # | 通道 | 由谁扫描 | 治理机制 |
|---|---|---|---|
| 1 | FabricLoader 的 mod 发现 | `fabric.modsFolder`，**Fabric 自己扫目录** | `FabricModsStaging` 换成暂存目录 |
| 2 | NeoForge game layer 模块 | `FabricGameLayerInjector`，扫**原始 `mods/`** | 合并为一个 composite 模块 |
| 3 | Fabric 的 mixin 配置 | `FabricMixinConfigBridge` | 注册进 FML 的 Mixin 服务 |
| 4 | Fabric 的 AW / classtweaker | `FabricAccessWidenerProcessor` | 转成 NeoForge 的 AW 条目 |
| 5 | jarjar 内嵌库 | 通道 1 / 2 各自展开 | `BundledLibArbiter`（1、2 内部各调一次） |

**通道 1 和 2 是两件不同的事**，这是最容易踩的坑：

```
FabricModsStaging        改 fabric.modsFolder → Fabric Loader 扫暂存目录（含改写过的副本）
FabricGameLayerInjector  自己扫原始 mods/    → 合并成 JPMS 模块（容易绕过上面的改写）
```

开发期实测过这个不对称造成的事故：某个 mod 内嵌的旧版库在通道 1 被正确剔除，
通道 2 又从原始 `mods/` 解包了一遍，于是旧版类盖掉新版，报 `NoSuchMethodError`。

> **结论：任何对 jar 内容的治理，都必须在所有展开点重复施加。**

### 三条架构主线

| 主线 | 负责的类 | 做的事 |
|---|---|---|
| mod 发现 | `JarFabricModSource` → `DualLoaderBootstrap` | 读 `fabric.mod.json`，递归展开 jar-in-jar，交给 FabricLoader 完成解析 / 冻结 / 入口点调用 |
| 类与字节码 | `FabricGameLayerInjector`、`FabricMixinConfigBridge`、`FabricAccessWidenerProcessor` | 合并 game layer 模块、注册 mixin 配置、施加 access widener |
| 运行时桥接 | `dual/`、`ffapi/` 下各 `*Bridge` | 创造页签、blockstate codec、菜单、HUD、DFU `TaggedChoice`、流体、附魔、掉落表等 |

**明确不做的，以及为什么**：

| 不做 | 原因 |
|---|---|
| 不启动 Fabric 的 `MixinBootstrap` | Mixin 的 `GlobalProperties` 是**全局单例**，通过 `ServiceLoader` 取第一个提供者。同时启动两套 Bootstrap 会抢这个状态 → `MixinFacade.<init>` NPE |
| 不启动游戏本身 | 本项目是 `-javaagent`，游戏由 FML 按原流程启动。接管启动流程会让本工具与 NeoForge 版本的耦合过深 |
| 不支持 Fabric datagen（`runDatagen`） | `fabric-data-generation-api-v1` 的客户端 mixin 依赖的 `ModelProvider` 在 26.3 被重构，注入点扫到 0 处。硬接会让客户端直接起不来，收益（只有 mod 作者用得到）远低于代价 |
| 不桥接 `jei_mod_plugin` 入口点 | 只调 `main` / `client` 两个入口点。代价：桥接过来的 mod 不出现在 JEI 里；收益：入口点调用面最小，出问题范围可控 |
| 不改 NeoForge / Fabric 源码 | 通过两者**开放的 SPI**（`ClassProcessorProvider`、`IExtensionPoint`、`IModProvider`）挂载。这样 NeoForge 升级时只需适配 SPI 变化，而不是维护 fork |

**为什么要"复用原版 Fabric API jar"而不是重写它**：

Fabric API 自带 45 个内嵌子模块。两种做法：

| 做法 | 优点 | 缺点 | 采用 |
|---|---|---|---|
| 重写成 NeoForge mod 形态 | 可控、可裁剪 | Fabric API 每次升级都要重新移植 45 个模块 | ✗ |
| 直接读原版 jar，展开子模块注册进 game layer | 升级只需换 jar | 需要处理内嵌库版本冲突（→ `BundledLibArbiter`） | ✓ |

选后者，代价是必须做内嵌库版本仲裁——但那是一个**可以通用化解决的工程问题**，
而重写 45 个模块的移植工作量是**持续成本**。

---

## 实现逻辑

### 1. mod 发现：不接管，只投喂

`JarFabricModSource` 实现 FML 的 `IModProvider`，把 Fabric jar 包装成 FML 能认的
`ModFile`，然后**把控制权交回 FabricLoader**——解析、依赖排序、入口点调用都由 Fabric
自己完成。这样避免了重新实现一遍 Fabric 的 mod 解析逻辑。

关键细节：**原生 modid 扫描必须递归进 jarjar 内层**。有些 mod 的下载包是「包装器」
（文件名带 `-standalone`），顶层只有 `META-INF/jarjar/metadata.json`，真正的
`neoforge.mods.toml` 在内层 jar 里。FML 的 `JarInJarDependencyLocator` 会把内层当独立
ModFile 加载，所以内层的 modid 也属于原生——只看顶层会把同 modid 的 Fabric 版也桥接
一遍，导致**注册两次**。

### 2. 双版本让位：一条规则，三处生效

**规则**：同一个 mod 同时有 Fabric 版和 NeoForge 版时，用 NeoForge 版，Fabric 版不桥接。

| 层面 | 类 | 不做的后果 |
|---|---|---|
| 发现层 | `JarFabricModSource` | 同 modid 注册两次 |
| 类加载层 | `FabricGameLayerInjector` | 两个模块导出同名包 → `ResolutionException: ... export package ... to module minecraft` |
| FabricLoader 自身 | `FabricModsStaging` | FabricLoader 仍看到 jar 并实例化入口点，但类不在 classpath → `Fabric entrypoints failed for Object: [...]` |

第三层最容易被忽略：**FabricLoader 的 mod 发现是它自己扫目录，完全不经过本工具的任何代码**。
所以必须把待桥接的 jar 硬链接到独立暂存目录，再把 `fabric.modsFolder` 指过去。

> **为什么用硬链接而不是复制**：暂存目录只是"给 FabricLoader 看的一个视图"，
> 文件内容与原 jar 完全一致。硬链接零拷贝（同一份 inode），建目录几乎无成本；
> 跨卷或文件系统不支持时才退化为复制。这样也保证了 Fabric 侧和 NeoForge 侧看到的是
> **同一个文件**，不会因为副本不同步产生"改了这个没改那个"的问题。

### 3. 内嵌库版本仲裁：Fabric Loader 不处理

Fabric mod 可以把依赖打进自己的 jar（`fabric.mod.json` 的 `jars` 字段，
实体在 `META-INF/jars/`）。**Fabric Loader 对此完全不仲裁**：

| 场景 | Loader 行为 |
|---|---|
| 两个 jar 声明同一 mod id | ✅ 报冲突 |
| 前提条件版本范围（`>= 2.0`） | ✅ 选满足的 |
| `META-INF/jars/` 内嵌库 | ❌ **不仲裁**，按**文件名**判重，`2.0.6` 和 `2.1.1` 视为不同模块共存 |

原因在 jarjar 的设计假设：内嵌库是"这个 mod 私有的依赖"，打包时应该已被展平去重。

双加载器环境里，同一个库会有四份在 classpath 上（主 Fabric API 一份 + 每个 mod 内嵌一份），
**旧的那份抢先定义类**，主环境代码调用新版 API 就 `NoSuchMethodError`。

**`BundledLibArbiter` 的规则**：解析内嵌 jar 的 模块名 + 版本，与主环境比

- 主环境版本**更高** → 剔除内嵌那份
- 主环境**没有**此模块 → 保留（如 `placeholder-api` 不在 Fabric API 里）
- 内嵌版本不低 → 保留

实现上返回**改写后的 jar 字节**而非原地改文件，所以暂存目录用改写版、`mods/` 里原文件不动。

> **为什么不在原地改 jar**：
> 1. `mods/` 是用户的目录，工具不应该修改它——用户可能还要用同一个 jar 去跑纯 Fabric 实例
> 2. 原地改需要备份，而备份会带来"哪个是最新的"的歧义
> 3. 仲裁结果依赖"主环境提供什么版本"，主环境变化时结论会变。写成派生副本，每次启动重新计算即可，
>    不需要用户清理旧结果
>
> 代价是每次启动都要重新解包+改写一遍。实测这部分开销 < 1s，相对启动总时长（约 3 分 20 秒）
> 可以忽略。

### 4. 注入点重映射：为什么需要一张表

NeoForge 26.3 对 Minecraft 做了**大量直接字节码 patch**（不走 mixin）。
Fabric mixin 的 `@At` 目标经常因此失效——典型情形是某个"标记调用"被删除了，
但**语义等价的位置仍然存在**。

禁用整个 mixin 会丢掉它承载的全部功能。正确做法是把注入点搬到语义等价位置。
`mixin-injection-remap.properties` 就是这个映射，共 **101 条规则**：

| 类型 | 条数 | 含义 |
|---|---|---|
| `DROP` | 50 | 显式放弃（必须写理由） |
| `METHOD` | 14 | 改挂到另一方法的入口/返回 |
| `DROP_METHOD` | 13 | 整个方法放弃 |
| `INVOKE` | 10 | 改挂到另一处调用 |
| `HANDLER_DESC` | 7 | 改 handler 描述符 |
| `NEW` | 2 | 改挂到构造调用 |
| `INVOKE_SLICE` | 2 | 带 slice 范围的调用改挂 |
| `RETURN` | 1 | 改挂到方法返回 |
| `HEAD` | 1 | 改挂到方法入口 |
| `SHADOW_RENAME` | 1 | 改 shadow 字段/方法名 |
| **合计** | **101** | |

格式示例：

```properties
net.fabricmc...BootstrapMixin#afterInitialize=RETURN
net.fabricmc...FooMixin#bar=INVOKE:Lnet/minecraft/Foo;baz()V
net.fabricmc...FluidMixin#x=DROP:NeoForge 删除了唯一的锚点，其语义已由 getMaxHeightFluidType 原生承担
```

> 这张表曾经是必填启动参数，漏传会**静默退化成空表**——101 条改挂全部失效、
> Fabric mixin 大面积悬空，且不报错。现已打包进 jar，不需要任何启动参数。

**为什么是"手工维护的映射表"而不是"自动推断"**：

自动推断"这个失效的注入点应该搬到哪"需要理解**语义等价性**，而字节码层面没有这个信息。
实际可行的启发式（比如"找最近的方法返回"）在多数情况下是错的，而且**错得隐蔽**——
mixin 能注入成功，但注入到了语义不对的位置，运行期表现为莫名其妙的行为偏差。

反过来说，这 101 条规则每一条都是**对照 `vendor/neoforge` 的实际 patch 逐个核对**的，
每条 `DROP` 都写明了放弃理由。这种"精确但昂贵"的选择，是为了避免"看似能跑但有隐藏错误"
的状态——后者在 mod 兼容层里是最难排查的故障类型。

### 5. 字节码兜底：给缺失方法补洞

即使做了第 3 步的仲裁，实测仍有旧版 `EventFactory` 进入 classpath。
追每一条路径的成本远高于直接补方法。

`ToolAgent.injectEventFactoryCreateCompat` 在 `EventFactory` 被 `defineClass` 时检查方法表，
**缺什么补什么**。补齐的方法：

| 方法 | 语义 |
|---|---|
| `create(Class)` | INVOKE_ALL |
| `create(Class, Behavior)` | 按 `behavior.name()` 分派 |
| `create(Class, Behavior, ExceptionHandling)` | 同上 |
| `invoker(Class, Behavior, ExceptionHandling)` | 同上 |
| `invokerUntil(Class, Object, ExceptionHandling)` | 遇返回值 ≠ passValue 即停 |

全部委托给 `EventFactoryCreateCompat`，用**旧版自带的** `createArrayBacked` +
`java.lang.reflect.Proxy` 实现等价语义。

**为什么"补方法"比"继续追来源"更划算**：

第 3 步的仲裁已经覆盖了已知的展开点，但开发期实测仍有旧版 `EventFactory` 进入 classpath
（多份副本、不同类加载器、缓存等）。追每一条路径要改动多个机制，且**每加一个新 mod 就可能
出现新路径**——这是开放集合，追不完。

而 `create(Class)` 的语义极其简单（`create(type, Behavior.INVOKE_ALL)`），且旧版自带的
`createArrayBacked` 已经存在，所以可以在运行时**自洽地补出来**。用一次性成本换掉一个
开放集合的问题。

### 6. 类加载器隔离与 TCCL

```
Bootstrap / Platform
  └─ AppClassLoader            ← 工具 jar 的普通类
       └─ TRANSFORMER          ← Fabric API（fabric.api._26._3 模块）、游戏类
```

App 层**看不到**子加载器里的类。所以 helper 里必须用 TCCL：
`Thread.currentThread().getContextClassLoader()` 在 modloading 阶段指向 TRANSFORMER。

跨加载器传对象时还有**类型同一性**问题：同名类如果不是同一个 `Class` 实例，`cast` 就会失败。
解决办法是把桥接口放在**没有模块声明占用**的包（`dev.mcloader.compat.dual.bridge`），
由 app classpath 提供，两边看到同一个 `Class`。

> **为什么是"新建一个中立包"而不是"复用某一侧的接口"**：
> JPMS 的 `ModuleClassLoader` 按 package → module 的映射委托加载。只要某个包被某个模块声明占用
> （比如所有 `net.fabricmc.fabric.*` 都归 `fabric.api._26._3`），另一个加载器就**永远拿不到
> 同一个 `Class`**——这不是配置问题，是模块系统的硬约束。所以共享类型只能放在
> **没有任何模块声明**的包里，由 app classpath 兜底。

### 7. 桥接层

工具用 mixin 把 Fabric API 的调用转接到 NeoForge 的原生实现。按冲突类型分三类处理：

| 冲突类型 | 处理方式 | 例子 |
|---|---|---|
| 接口默认方法冲突 | 用 AW 改挂让 Fabric 接口成为 NeoForge 接口的父接口 | `Conflicting default methods` |
| 机制互斥，不能共存 | 禁用 Fabric 侧，由工具自带 mixin 补回意图 | 创造页分页、blockstate codec |
| 参数丢失 | `@WrapOperation` 精确替换那一处调用 | Indigo 的 `emitQuads` 丢 world 上下文 |

第三类典型例子：`FabricBlockStateModel.emitQuads()` 的参数里有 `level` / `pos` / `state`，
但方法体只写了 `collectParts(random, parts)`，把三个都丢了。NeoForge 的
`DynamicBlockStateModel` 因此用空世界转发，任何依赖 `level.getModelData(pos)` 的模型
（AE2 的线缆）都拿不到数据、一个几何都不生成。修复方式是精确替换那一处调用。

**为什么分三类而不是统一用一种手段**：

| 若统一用 | 问题 |
|---|---|
| 全部 `@WrapOperation` | 接口默认方法冲突在**类型层面**就失败（`IncompatibleClassChangeError`），运行时注入救不了 |
| 全部禁用 + 重写 | 丢掉原 mixin 承载的全部功能，且重写成本高、易漏 |
| 全部 AW 改挂 | 只适用于"访问权限/继承关系"类冲突，改不了"参数丢失"和"机制互斥" |

所以按**冲突发生在哪一层**来选手段：类型层用 AW、机制层用替代实现、调用层用 `@WrapOperation`。
判别方法是看 `javap -c` 的实际调用签名，而不是猜（这也是踩过的坑，见下）。

---

## 参考的项目

本项目的核心难点是"如何让两套加载器在同一 JVM 内共存"，这方面已有多个成熟项目探索过。
以下是**实际查阅、参考或复用的**上游项目，及其与本项目的关系。

### 直接参考实现思路（Apache-2.0）

| 项目 | 作者 | 用途 |
|---|---|---|
| **[ForgifiedFabricAPI](https://github.com/Sinytra/ForgifiedFabricAPI)** | [Sinytra](https://github.com/Sinytra) | **主要参考。** Fabric API 的 NeoForge 移植实现。本项目的多个桥接组件对齐了它的做法：流体类型、掉落表、创造页签、菜单、blockstate 模型加载、HUD 注册。代码中以 `对齐 FFAPI 的 ...` 注明出处 |
| **[ForgifiedFabricLoader](https://github.com/Sinytra/ForgifiedFabricLoader)** | [Sinytra](https://github.com/Sinytra) | 参考其在 FML 之上实现 Fabric Loader API 的切面选择（`BridgeFabricLauncher` / `BridgeGameProvider` 的思路来源） |
| **[Sinytra Connector](https://github.com/Sinytra/Connector)** | [Sinytra](https://github.com/Sinytra) | 架构参考。学习其"如何让 NeoForge 看见 Fabric mod"的整体分层；本项目因版本与取舍不同（见下）未复用其代码 |

### 运行时依赖（作为数据源，不修改）

| 项目 | 许可证 | 用途 |
|---|---|---|
| **[Fabric API](https://github.com/FabricMC/fabric-api)** | Apache-2.0 | **运行时读取**。工具解析 `mods/` 里的原版 `fabric-api-*.jar`，展开其内嵌的 45 个子模块并注册进 game layer。不重写、不打包 |
| **[Fabric Loader](https://github.com/FabricMC/fabric-loader)** | Apache-2.0 | **运行时依赖**。`fabric-loader.jar` 必须与工具同时在 classpath，由它完成 mod 解析、依赖排序、入口点调用 |

### 平台与基础设施

| 项目 | 许可证 | 用途 |
|---|---|---|
| **[NeoForge](https://github.com/neoforged/NeoForge)** | LGPL-2.1 | 目标平台。通过其开放的 `ServiceLoader` 扩展点（`IModProvider`、`ClassProcessor`、`IDependencyLocator`）挂载，不修改其源码 |
| **[FancyModLoader](https://github.com/neoforged/FancyModLoader)** | LGPL-2.1 | NeoForge 的 mod 加载器。工具的 `ClassProcessor` 挂进它的 ClassProcessor 有向图 |
| **[SpongePowered Mixin](https://github.com/SpongePowered/Mixin)** | MIT | 字节码注入。NeoForge 26.3 与 Fabric 使用的是**同一份** Mixin（`0.17.5+mixin.0.8.7`），这是本方案可行的前提之一 |
| **[ModLauncher](https://github.com/MinecraftForge/ModLauncher)** | LGPL-3.0 | FML 的启动框架（`ITransformationService` 体系） |
| **[ASM](https://gitlab.ow2.org/asm/asm)** | BSD-3-Clause | 字节码读写 |
| **[Gson](https://github.com/google/gson)** | Apache-2.0 | 解析 `fabric.mod.json` |
| **[Guava](https://github.com/google/guava)** | Apache-2.0 | 集合与图算法 |

### 开发期引用的上游源码

以下项目的源码被拉到 `vendor/` 下作为只读参考。**它们不入版本库**
（`.gitignore` 已排除，原因见[仓库说明](#仓库说明)），用 `scripts/fetch-vendor.sh` 按固定
commit 拉取：

| 目录 | 项目 | 固定 commit | 用途 |
|---|---|---|---|
| `vendor/fml/` | neoforged/FancyModLoader | `3e56443` | **构建必需**：`build.sh` 对着它的真实 SPI 与 toposort 源码编译 |
| `vendor/ffapi/` | Sinytra/ForgifiedFabricAPI | `5d3d09a` | 主要实现参考 |
| `vendor/ffloader/` | Sinytra/ForgifiedFabricLoader | `41d9514` | 切面选择参考 |
| `vendor/fabric-api/` | FabricMC/fabric-api | `4fffd97` | 实现参考 |
| `vendor/fabric-loader/` | FabricMC/fabric-loader | `cb9523b` | 实现参考 |
| `vendor/neoforge/` | neoforged/NeoForge | `4dfee60` | 目标平台（LGPL-2.1） |
| `vendor/mixin/` | SpongePowered/Mixin | `4053421` | 字节码注入（MIT） |
| `vendor/modlauncher/` | MinecraftForge/ModLauncher | `b5f35aa` | FML 启动框架（LGPL-3.0） |

```bash
bash scripts/fetch-vendor.sh        # 只拉 fml（构建必需，约 4M）
bash scripts/fetch-vendor.sh all    # 拉全部（约 69M）
```

> 除 `fml` 外的项目只在"查实现"时用得到。`build-tool.sh` 不依赖 `vendor/`。
> 各副本保留原始许可证文件，版权归各自作者。

### 与本项目的关键差异

为免误解，明确说明本项目**没有**做什么：

- **不是 Connector 的 26.3 移植**。Connector 把 Fabric API **重写成** NeoForge mod；
  本项目直接复用原版 Fabric API jar。这带来不同的兼容性边界（见[已知限制](#已知限制)）。
- **不做映射翻译**。26.3 的 NeoForge 与 Fabric 已统一命名空间，不需要中间映射层。
- **不复用上述项目的代码**。桥接层是按 Fabric API 与 NeoForge 的实际接口重新实现的，
  参考的是**做法与切面选择**，不是逐行移植。

---

## 构建与运行

完整步骤见 [`docs/mcloader-操作手册.md`](docs/mcloader-操作手册.md)，这里是速览。

### 环境

| 项 | 要求 |
|---|---|
| NeoForge | 26.3.0.119 |
| 运行 JDK | **25**（JDK 27 能起来但 LWJGL 会退回 legacy backend，字体加载易崩） |
| 客户端 JVM | 必须带 `--add-modules jdk.incubator.vector` |
| `fabric-loader.jar` | 与工具同时在 classpath，且**追加在末尾** |

> 为什么追加在末尾：`fabric-loader.jar` 和 `sponge-mixin.jar` 都声明了
> `META-INF/services/org.spongepowered.asm.service.IGlobalPropertyService`，
> Mixin 的 `GlobalProperties` 用 `ServiceLoader` 取**第一个**提供者。fabric-loader 的实现
> 会转手问 `FabricLauncherBase.getProperties()`，此时 Fabric 还没启动 → `MixinFacade.<init>` NPE。

### 构建

```bash
bash compat/build.sh        # 纯逻辑子集 + 自测（不需要游戏 jar）
bash compat/build-tool.sh   # 打工具 jar（需要游戏 jar）
```

只有 `build-tool.sh` 能产出可用的工具 jar。

### 运行

```bash
# 服务端
cd runtime/neoforge-server && bash mcloader-run.sh boot.log
# 期望：status=done / mixin-errors=0

# 客户端（到标题画面）
cd runtime/client && python mcloader-client-run.py neoforge client.log

# 客户端直接进单人世界
cd runtime/client && python cdb-quickplay.py dual.log "新的世界" 600
```

### 放 mod

把 jar 丢进 `mods/` 即可，**不需要手工处理**。双版本让位、内嵌库版本仲裁都由工具自动完成。
判定结果看日志：

```bash
grep "Skipping Fabric build of\|superseded by native\|dropping bundled" latest.log
```

---

## 已知限制

| 限制 | 原因 |
|---|---|
| 不支持 Fabric 的 datagen 入口（`runDatagen`） | 相关客户端 mixin 已让位，避免注入点扫到 0 处导致启动失败 |
| 桥接过来的 mod 不出现在 JEI 里 | 只调用 `main` / `client` 两个入口点，不调 `jei_mod_plugin` |
| 只面向 26.3 | 注入点重映射表是针对 26.3 的 NeoForge patch 逐个核对的，换版本需重做 |
| 部分 Fabric API 模块未完整桥接 | 详见 `docs/mcloader-原理说明.md` §9 的默认让位清单 |
| 需要 JDK 25 | NeoForge 26.3 的强制要求 |

### PoC 性质带来的技术债

这些不是"已知不做"，而是"没做完"——如果要把它做成生产级项目，这些是必须先解决项：

| 技术债 | 具体表现 | 加固方向 |
|---|---|---|
| **故障驱动实现** | 大量桥接是"观察到症状 → 定位 → 修"。缺少系统性的边界覆盖，容易留下"对这个 mod 组合有效"的脆弱点 | 按 Fabric API 模块逐个做一致性测试，而不是等踩到再修 |
| **验证面窄** | 只在 1 个客户端 + 1 个服务端上跑过，10 个 mod 的组合。未做多 mod 排列组合、长期运行、并发场景 | 建自动化测试矩阵 |
| **无回归测试** | `build.sh` 的三个自测只覆盖 AW 解析和 mixin 桥接的结构完整性，不覆盖桥接行为 | 补行为级测试（可参考 FFAPI 的做法） |
| **注入点重映射靠人工核对** | 101 条规则是逐个对照 `vendor/neoforge` 的 patch 核出来的，版本升级后需重做 | 建"patch 差异 → 失效注入点"的自动检测 |
| **错误恢复能力弱** | 多数桥接失败是"抛异常让启动失败"，缺少降级路径 | 关键桥接加 fallback |
| **文档中的"未实测"部分** | 少数机制是按源码推导的，没有运行验证 | 逐条补验证，或明确标注 |

---

## 文档

| 文档 | 内容 |
|---|---|
| [`docs/mcloader-操作手册.md`](docs/mcloader-操作手册.md) | 装、构建、启动、放 mod、系统属性、故障速查 |
| [`docs/mcloader-原理说明.md`](docs/mcloader-原理说明.md) | 五条通道、仲裁规则、字节码兜底、类加载器隔离、踩坑记录 |
| [`docs/dual-loader-transform-pipeline.md`](docs/dual-loader-transform-pipeline.md) | NeoForge 26.3 的 ClassProcessor 拓扑排序、AT 与 Mixin 的串行叠加语义 |

---

## 贡献

> **本项目是 AI 实现的 PoC，没有维护承诺。** 欢迎 fork 或借鉴，但不保证回应 issue/PR。
> 如果你打算把它做成生产级项目，下面这些是接手时最有用的部分。

**代码规模**：67 个源文件 / 约 13.9k 行 Java + 5 个 mixin 配置。

### 排查方法论（比任何单条规则都重要）

1. **先查源码，再动运行时。** 遇到注入点/接口冲突，先看 `vendor/ffapi` 和
   `vendor/fabric-api` 的实现，优先对齐上游做法。
2. **对照实验是唯一可靠的归因手段。** 任何"是不是本层的问题"，都跑一次纯 NeoForge 对照组
   （`plain-run.sh` / `cdb-plain.py`）。同一个错误在纯 NeoForge 下也出现，就不是本层的问题。
3. **不要动不动就禁用。** 禁用某个 mixin 之前，先查谁引用它，并提供桥接或替代方案。
4. **"最后一条日志"不等于"卡住的位置"。** 判断卡死要看**调用栈**，不要只看 `tail`。
5. **同一个逻辑有多个入口时，逐个确认。** 五条通道就是教训：修了一条不等于修了全部。

### 提交前

```bash
bash compat/build.sh        # 三个自测必须全绿
```

自测对着 `vendor/fml` 的真实 SPI 跑，不是 mock。

### 如果要接手

建议顺序：

1. 先读 `docs/mcloader-原理说明.md` 的 §3「五条通道」——这是理解全局的钥匙
2. 再读 §10「排查方法论」和 §11「踩坑记录」——省下大量重复试错
3. 然后看上面「PoC 性质带来的技术债」，挑一项开始加固
4. 改动前先跑 `bash compat/build.sh` 确认基线是绿的

---

## 许可证

本项目采用 **[Apache License 2.0](LICENSE)**。

```
Copyright 2026 The MCLoader Contributors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

### 为什么选 Apache-2.0

| 考虑 | 说明 |
|---|---|
| 参考的 FFAPI 是 Apache-2.0 | Apache-2.0 §4 要求保留归属声明。同许可证最省事，`NOTICE` 里已列明参考点 |
| 运行时加载的 Fabric API / Loader 是 Apache-2.0 | 兼容 |
| 明确授予专利许可 | Apache-2.0 含专利授权条款，比 MIT 更完备 |
| 与 LGPL 组件的关系 | 本项目以 `-javaagent` **外部挂载** NeoForge/FML，不修改源码、不静态链接、不分发其二进制 → 属于"使用"而非"衍生"，不触发 LGPL 传染性 |

完整第三方声明见 **[`NOTICE`](NOTICE)**。

### 分发时的注意事项

| 情形 | 要求 |
|---|---|
| 只分发工具 jar | 遵守 Apache-2.0，保留 `LICENSE` 与 `NOTICE` |
| **捆绑** NeoForge / FML 的 jar | 需遵守 LGPL-2.1 / LGPL-3.0 条款（提供源码或书面要约等） |
| 包含 `vendor/` 目录 | 内含 LGPL 代码，需逐个子目录保留原始许可证；**建议不入库**（见下） |

> 以上不构成法律意见。

---

## 仓库说明

### `vendor/` 不入版本库

`vendor/` 下是上游源码的只读副本（69M），**已加入 `.gitignore`**，原因：

1. 含 **LGPL-2.1 / LGPL-3.0** 代码（`fml`、`neoforge`、`modlauncher`），随仓库分发需遵守对应条款
2. 不代表本项目版权，混在一起会让许可证边界模糊
3. 69M 体积不适合进 git

但 `compat/build.sh` 需要 `vendor/fml` 里的两个源码目录（`neoforgespi/transformation`、
`fml/loading/toposort`）才能编译纯逻辑子集。所以提供抓取脚本：

```bash
bash scripts/fetch-vendor.sh          # 只拉 build.sh 必需的（fml，约 4M）
bash scripts/fetch-vendor.sh all      # 拉全部（查实现用，约 69M）
bash scripts/fetch-vendor.sh fml ffapi  # 拉指定的
```

脚本按 **固定 commit** 拉取，与本文档「参考的项目」表格里的提交号一致，保证可复现。

### clone 之后怎么跑起来

```bash
git clone <repo> && cd MCLoader

bash scripts/fetch-vendor.sh     # 1. 拉构建必需的上游源码（fml）
bash compat/build.sh             # 2. 编译纯逻辑子集 + 跑三个自测

# 3. 准备游戏环境（不在仓库里，需按文档安装）
#    见 docs/mcloader-操作手册.md §2「安装」
bash compat/build-tool.sh        # 4. 打工具 jar
```

`runtime/` 整个目录也不入库（1.5G 游戏本体 + 存档 + mod），需要按操作手册重新安装。

---

## 致谢

- [Sinytra](https://github.com/Sinytra) 的 Connector / ForgifiedFabricAPI / ForgifiedFabricLoader
  三个项目，为本领域提供了最关键的先例与实现参考
- [FabricMC](https://github.com/FabricMC) 的 Fabric API 与 Fabric Loader
- [NeoForged](https://github.com/neoforged) 的 NeoForge 与 FancyModLoader
- [SpongePowered](https://github.com/SpongePowered) 的 Mixin

---

<sub>本项目与 Mojang、Microsoft、FabricMC、NeoForged、Sinytra 均无隶属关系。
Minecraft 是 Mojang Studios 的商标。</sub>
