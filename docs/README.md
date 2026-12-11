# MCLoader 文档

> ⚠️ **本项目由 AI（大语言模型）实现，用途仅限「想法验证」（PoC），不适合生产环境。**
> 详见[项目性质说明](../README.md#关于本项目的性质)。
>
> 项目总览、原理速览、参考项目列表见根目录 [`README.md`](../README.md)。

`mcloader-compat-tool.jar` 是**启动期 `-javaagent` 工具**，让 Fabric mod 跑在 NeoForge 26.3 上。
它**不是 mod**：没有 `neoforge.mods.toml`、不进 `mods/`、不产生 `ModContainer`、不参与依赖解析。

---

## 读哪份

| 我想…… | 看这份 |
|---|---|
| **装一遍跑起来** / 查某条命令 / 看到报错怎么办 | [**操作手册**](mcloader-操作手册.md) |
| **搞懂为什么这么设计** / 为什么某条规则必须那样 | [**原理说明**](mcloader-原理说明.md) |
| 查 NeoForge 26.3 的 ClassProcessor 顺序、AT 与 Mixin 的叠加语义 | [**字节码管线分析**](dual-loader-transform-pipeline.md) |

三份文档的分工：

| 文档 | 回答什么 | 适合谁 |
|---|---|---|
| 操作手册 | 我要敲什么命令、看到什么算正常 | 使用者、部署者 |
| 原理说明 | 为什么这样设计、每条规则的依据、踩过什么坑 | 维护者、排查疑难的人 |
| 字节码管线分析 | 源码级的机制论证（拓扑排序、串行叠加序） | 深入改机制的人 |

---

## 30 秒上手

```bash
# 1. 构建工具 jar
bash compat/build-tool.sh

# 2. 服务端启动
cd runtime/neoforge-server && bash mcloader-run.sh boot.log
# 期望输出：status=done  /  mixin-errors=0

# 3. 客户端启动（到标题画面）
cd runtime/client && python mcloader-client-run.py neoforge client.log

# 4. 客户端直接进世界（CDB 包裹）
cd runtime/client && python cdb-quickplay.py dual.log "新的世界" 600
```

**放 mod 就是丢进 `mods/`，不需要任何手工处理**——双版本让位、内嵌库版本仲裁都由工具自动完成。
判定结果看日志：

```bash
grep "Skipping Fabric build of\|superseded by native\|dropping bundled" latest.log
```

---

## 它做什么

三条主线，缺一条都跑不起来：

| 主线 | 负责的类 | 做的事 |
|---|---|---|
| **mod 发现** | `JarFabricModSource` → `DualLoaderBootstrap` | 读 `mods/` 里每个 jar 的 `fabric.mod.json`，递归展开 jar-in-jar，交给 FabricLoader 完成解析 / 冻结 / 入口点调用 |
| **类与字节码** | `FabricGameLayerInjector`、`FabricMixinConfigBridge`、`FabricAccessWidenerProcessor` | 把 Fabric jar 合并进 NeoForge game layer 模块；把 Fabric 的 mixin 配置注册进 FML 的 Mixin 服务；施加 Fabric 的 access widener |
| **运行时桥接** | `dual/`、`ffapi/` 下各 `*Bridge` | 创造页签分页、blockstate 模型 codec、菜单、HUD、DFU `TaggedChoice`、流体、附魔、掉落表等 |

**它不做的**：不启动 Fabric 的 `MixinBootstrap`（会和 NeoForge 的 Mixin 服务抢全局状态）；
不启动游戏；不做 Fabric 的 datagen。

---

## 三条最常被误解的规则

这三条都是"看起来应该由 Fabric Loader 处理、实际上必须工具层补"的：

### 1. 同一个 mod 有 Fabric 版和 NeoForge 版时，用 NeoForge 版

必须在**三个层面**同时生效（发现层、类加载层、FabricLoader 自己的目录扫描），少一层就崩。
→ [原理说明 §4](mcloader-原理说明.md#4-双版本让位为什么必须三层同时生效)

### 2. mod 内嵌的旧版库要被主环境的高版本顶替

**Fabric Loader 对 `META-INF/jars/` 内嵌库完全不仲裁**（按文件名判重，`2.0.6` 和 `2.1.1`
被视为不同模块共存）。工具用 `BundledLibArbiter` 自动仲裁，且必须在**所有 jar 展开点**施加。
→ [原理说明 §5](mcloader-原理说明.md#5-内嵌库版本仲裁fabric-loader-为什么不处理)

### 3. 注入点重映射表随 jar 分发，不需要启动参数

101 条规则。曾经是必填参数，漏传会**静默退化成空表**、Fabric mixin 大面积悬空且不报错。
→ [原理说明 §6](mcloader-原理说明.md#6-注入点重映射为什么需要一张表)

---

## 环境要求

| 项 | 要求 |
|---|---|
| NeoForge | **26.3.0.119**，MC 26.3 |
| 运行 JDK | **25**（JDK 27 能起来但 LWJGL 会退回 legacy backend，字体加载易崩） |
| 客户端 JVM | 必须带 `--add-modules jdk.incubator.vector`（JEI 的 Lucene 索引） |
| `fabric-loader.jar` | 与工具 jar 同时在 classpath，且**追加在末尾** |
| `fabric-api` | 放 `mods/` 目录 |

细节见 [操作手册 §1](mcloader-操作手册.md#1-环境要求)。
