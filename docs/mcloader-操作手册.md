# MCLoader 操作手册

> ⚠️ **本项目由 AI（大语言模型）实现，用途仅限「想法验证」（PoC），不适合生产环境。**
> 详见[项目性质说明](../README.md#关于本项目的性质)。

> 照着做就行。原理、设计取舍、踩坑记录在 [`mcloader-原理说明.md`](mcloader-原理说明.md)。
> 本文只回答"我要做什么，敲什么命令，看到什么算正常"。

`mcloader-compat-tool.jar` 是**启动期 `-javaagent` 工具**，让 Fabric mod 跑在 NeoForge 26.3 上。
它**不是 mod**：没有 `neoforge.mods.toml`、不进 `mods/`、不产生 `ModContainer`、不参与依赖解析。

---

## 目录

1. [环境要求](#1-环境要求)
2. [安装](#2-安装)
3. [构建](#3-构建)
4. [启动](#4-启动)
5. [放 mod](#5-放-mod)
6. [系统属性](#6-系统属性)
7. [诊断与验证](#7-诊断与验证)
8. [常见故障速查](#8-常见故障速查)

---

## 1. 环境要求

| 项 | 要求 | 说明 |
|---|---|---|
| NeoForge | **26.3.0.119** | MC 26.3 |
| 运行 JDK | **25** | `26.3.json` 里 `java-runtime-epsilon` 要求 `majorVersion=25`。JDK 27 能起来，但 LWJGL 3.4.3 会退回 Unsafe legacy backend，字体加载阶段容易 `0xC0000005` |
| 编译目标 | `--release 25` | |
| 客户端 JVM 参数 | `--add-modules jdk.incubator.vector` | JEI 的 Lucene 索引靠它；不加会慢到十几分钟（见 [§4.4](#44-为什么慢)） |
| `fabric-loader.jar` | 与工具 jar **同时**在系统 classpath，且**追加在末尾** | 顺序错了 Mixin 的 `GlobalProperties` 会选错实现 → `MixinFacade.<init>` NPE |
| `fabric-api` | 放 `mods/` 目录 | 它自己带 45 个内嵌子模块 |

---

## 2. 安装

三份**独立**的安装，互不干扰：

| 安装 | 目录 | installer | 用途 |
|---|---|---|---|
| NeoForge 客户端 | `runtime/client/neoforge` | `neoforge-installer.jar` | 双加载器主战场 |
| NeoForge 服务端 | `runtime/neoforge-server` | 同上 | 服务端验证 |
| Fabric 客户端 | `runtime/client/fabric` | `fabric-installer.jar` | 对照组：纯 Fabric 基线 |

> 不走官方启动器：本工具要自己拼 `-javaagent` 并往 classpath 末尾追加 jar，
> 官方启动器没有这么细的 JVM 参数入口（而且每次启动会重写 version json）。

### 2.1 准备 installer 与原版 jar

`runtime/artifacts/` 下需要四个文件：

| 文件 | 说明 |
|---|---|
| `neoforge-installer.jar` | NeoForge 26.3.0.119 安装器 |
| `fabric-installer.jar` | Fabric 安装器 1.1.0 |
| `client-26.3.jar` | 原版 26.3 客户端（约 40 MB） |
| `server.jar` | 原版 26.3 服务端 |

### 2.2 NeoForge 客户端

```bash
cd runtime
java -jar artifacts/neoforge-installer.jar --installClient client/neoforge
```

**原版那层要自己补**（installer 只装 NeoForge 引导层，不生成原版 version json）：

```bash
mkdir -p client/neoforge/versions/26.3
cp artifacts/26.3.json        client/neoforge/versions/26.3/26.3.json
cp artifacts/client-26.3.jar  client/neoforge/versions/26.3/26.3.jar
```

资源文件放 `runtime/client/assets/`，脚本用 `--assetIndex 34` 指向 `assets/indexes/34.json`。

### 2.3 NeoForge 服务端

```bash
cd runtime
java -jar artifacts/neoforge-installer.jar --installServer neoforge-server
```

首次启动前把 `neoforge-server/eula.txt` 改成 `eula=true`。

### 2.4 Fabric 客户端（可选，只做对照）

```bash
cd runtime
java -jar artifacts/fabric-installer.jar client \
  -dir client/fabric -mcversion 26.3 -loader 0.20.1
```

它**只装 loader 那层**，原版层同样要自己补：

```bash
mkdir -p client/fabric/versions/26.3
cp artifacts/26.3.json        client/fabric/versions/26.3/26.3.json
cp artifacts/client-26.3.jar  client/fabric/versions/26.3/26.3.jar
```

`client/fabric/libraries/` 里的原版库最省事的做法是从 `client/neoforge/libraries` 整体拷一份
（两个 profile 的库版本完全一致）。

> installer 升级后参数名可能变，`java -jar artifacts/fabric-installer.jar help` 为准。

### 2.5 装完自检

```bash
# NeoForge：两个 version 目录都要在
ls runtime/client/neoforge/versions/          # 期望：26.3  neoforge-26.3.0.119

# 启动参数文件（Windows 必须 win_args.txt，类路径是 ';' 分隔）
head -3 runtime/neoforge-server/libraries/net/neoforged/neoforge/26.3.0.119/win_args.txt

# Fabric loader 是否就位
python -c "import json;d=json.load(open('runtime/client/fabric/versions/fabric-loader-0.20.1-26.3/fabric-loader-0.20.1-26.3.json'));print(d['mainClass'], d['inheritsFrom'])"
```

---

## 3. 构建

```bash
bash compat/build.sh        # 纯逻辑子集：编译 + 自测，产出 compat/out
bash compat/build-tool.sh   # 打 jar：compat/build/mcloader-compat-tool.jar
```

| 脚本 | 编哪些包 | 要不要游戏 jar |
|---|---|---|
| `build.sh` | `aw` + `mixin`（纯逻辑，不引用游戏类） | **不要**，只挂 `lib/` + `fabric-loader.jar` |
| `build-tool.sh` | `src/main/java` 全部（含 `dual` / `ffapi` 里的真 mixin 类） | **要** |

**只有 `build-tool.sh` 能产出能用的工具 jar**；`build.sh` 的价值是"不依赖游戏 jar 就能验证纯逻辑"。

> ⚠️ **`build.sh` 需要 `vendor/fml` 的源码**（对着真实 SPI 编译，不是 mock）。
> `vendor/` 不入版本库，clone 后先跑：
>
> ```bash
> bash scripts/fetch-vendor.sh        # 只拉 fml（约 4M）
> bash scripts/fetch-vendor.sh all    # 拉全部（查实现用，约 69M）
> ```

`build.sh` 编译完会跑三个自测（对着 `vendor/fml` 的真实 SPI，不是 mock），任一抛异常就停：

```
dev.mcloader.compat.aw.SelfTest         # access widener 解析 / 改挂的基本正确性
dev.mcloader.compat.aw.OrderingTest     # AW 条目之间的先后顺序不影响结果
dev.mcloader.compat.mixin.BridgeTest    # mixin 配置桥接后的结构完整性
```

`build-tool.sh` 会打印注入点重映射表的规则条数：

```
bundled remap table: 101 rule(s)
built: .../mcloader-compat-tool.jar
```

> ⚠️ **删过类之后必须手动清 `compat/build/classes` 里对应的 `.class` 和 `.json`**，
> 否则会打进 jar。`build-tool.sh` 不清空 `build/classes`（避免批量删除触发安全策略）。

---

## 4. 启动

### 4.1 服务端

```bash
cd runtime/neoforge-server

bash mcloader-run.sh boot.log                      # 正常启动
bash mcloader-run.sh boot.log -Dmcloader.diag=true # 临时追加参数
GRACE=15 bash mcloader-run.sh boot.log             # 启动后多等 15s 再收日志（慢 mod 需要）

bash plain-run.sh plain.log                        # 对照组：纯 NeoForge，无 agent、无 -Dmcloader.*
```

输出固定两行，直接用来判断：

```
status=done|exited|failed|timeout log=boot.log
mixin-errors=0
```

`status=done` + `mixin-errors=0` 就是成功。

### 4.2 客户端

```bash
cd runtime/client

python mcloader-client-run.py neoforge client.log              # 普通启动（到标题画面）
python mcloader-client-run.py neoforge client.log --keep       # 结束后不杀进程
python mcloader-client-run.py neoforge client.log --no-dual    # 不带兼容层
python mcloader-client-run.py fabric fab.log                   # Fabric profile

# 直接进单人世界
python mcloader-client-run.py neoforge world.log --quickplay "新的世界"

# CDB 包裹版（忽略间歇性 first-chance 访问违例）
python cdb-quickplay.py dual.log "新的世界" 600
python cdb-plain.py plain-world.log "新的世界" 420             # 对照组
```

**`cdb-quickplay.py` 读项目根目录的 `dual64-world.log.cmdline` 作命令行模板。**
改完 `mcloader-client-run.py` 的参数后，必须先跑一次它刷新模板，否则 cdb 脚本还在用旧命令行。

```bash
cd runtime/client && python mcloader-client-run.py neoforge tpl.log    # 生成 tpl.log.cmdline
cp runtime/client/tpl.log.cmdline dual64-world.log.cmdline             # 覆盖模板
```

### 4.3 音频后端（影响启动稳定性）

两个启动脚本默认给子进程设 `ALSOFT_DRIVERS=null`，即**静音启动**。要声音：

```bash
MCLOADER_SOUND=wasapi python mcloader-client-run.py neoforge client.log   # 或 winmm
```

> 🔴 **不设这个会间歇性卡死**，而且极易误判成"卡在模型烘焙"。
> 详见 [§8](#8-常见故障速查) 的对应条目。

### 4.4 为什么慢

启动慢往往是**假象**，真正在跑的东西不打日志：

| 阶段 | 实测耗时 | 说明 |
|---|---|---|
| JEI 建搜索索引 | **22.8s** | 4098 个 ingredient，`IndexWriter.close()` 在 Render thread 上同步执行，日志完全静默。**不给 `--add-modules jdk.incubator.vector` 会慢到十几分钟** |
| 首次模型烘焙 + 着色器编译 | ~30s | |
| 集成服务端启动 | ~15s | |
| **我们这层工具** | **< 3s** | |

dual 模式从启动到进世界约 **3 分 20 秒**，留 **600s 以上**观察窗口。

判断方法：**抓栈，不要猜**。

```bash
bash grab-stack.sh stack.txt 120      # 等 120s 后抓一次
```

- Render thread 在 `mezz.jei.modshade...lucene...` → 在 JEI 建索引，等它
- Worker-Main 全是 `ForkJoinPool.awaitWork`（idle）+ Render thread 在跑 → 不是烘焙
- `jstack` 本身卡住不返回 → JVM 进不了 safepoint，主线程在 native 里（GL / 驱动），
  这时要看 CDB 和安全软件的日志，不是 Java 栈

---

## 5. 放 mod

### 5.1 基本规则

把 jar 丢进 `runtime/client/neoforge/mods/`（或服务端对应目录）即可，**不需要任何手工处理**：

| 情况 | 工具自动做什么 |
|---|---|
| 同一 mod 同时有 Fabric 版和 NeoForge 版 | 用 NeoForge 版，Fabric 版不桥接 |
| mod 内嵌了旧版 Fabric API 子模块 | 用主环境的高版本，剔除内嵌旧版 |
| mod 只依赖 Fabric API | 正常桥接 |

**什么都不用做。** 启动日志会打印判定结果，想确认就搜关键字。

### 5.2 确认判定结果

```bash
# 双版本让位
grep "Skipping Fabric build of" latest.log
grep "superseded by native" latest.log

# 内嵌库版本仲裁
grep "dropping bundled" latest.log
grep "Bundled lib arbitration" latest.log
```

正常输出形如：

```
Skipping Fabric build of 'sodium' (sodium-fabric-0.9.4-mc26.3.jar): ...
mods/modmenu-21.0.3.jar dropping bundled fabric-api-base 2.0.6 (host provides 2.1.1)
game layer/modmenu-21.0.3.jar dropping bundled fabric-api-base 2.0.6 (host provides 2.1.1)
Bundled lib arbitration: 1 jar(s) rewritten in staging
```

> `mods/` 里的**原 jar 不动**，改写只作用于暂存目录和临时文件。

### 5.3 离线检查某个 jar 该不该剔内嵌库

工具在启动时自动做这件事，**平时不需要用这个脚本**。它用于：

- 想在不启动游戏的情况下确认某个 jar 内嵌了什么、会不会跟主环境冲突
- 某个 jar 的仲裁结果可疑，想单独验证
- 改过 `BundledLibArbiter` 之后做回归

```bash
# 只看会剔什么，不改文件
python runtime/tools/drop-bundled-libs.py \
  runtime/client/neoforge/mods/modmenu-21.0.3.jar \
  --against runtime/client/neoforge/mods/fabric-api-0.169.0+26.3.jar \
  --dry-run

# 真的改（会先备份成 .orig）
python runtime/tools/drop-bundled-libs.py \
  runtime/client/neoforge/mods/modmenu-21.0.3.jar \
  --against runtime/client/neoforge/mods/fabric-api-0.169.0+26.3.jar
```

输出形如：

```
-  剔除 fabric-api-base-2.0.6+fcdff87f5d.jar（内嵌 2.0.6 < 主环境 2.1.1）
-  剔除 fabric-key-mapping-api-v1-2.0.8+3434d6d95d.jar（内嵌 2.0.8 < 主环境 2.1.2）
+  保留 placeholder-api-3.2.0+26.3.jar（主环境没有此模块）

将剔除 5 个、保留 1 个。
```

判定依据是**模块名 + 版本比较**：只有主环境版本更高时才剔除；
主环境没有的模块（如 `placeholder-api` 不在 Fabric API 里）原样保留。

`--against` 可以给多次，把所有"主环境提供者"都列上。

> ⚠️ 这个脚本会**直接改 jar 文件**（有 `.orig` 备份），而工具运行时的仲裁只改
> 暂存目录和临时文件、不动 `mods/` 里的原文件。所以**不要**用这个脚本去"预防"——
> 让工具自动做就行，改了反而不方便回退。

### 5.4 暂时不用的 mod

挪到 `runtime/mods-hold/`。不要删，可能是缺依赖而不是不兼容。

### 5.5 已知不支持

- **Fabric 的 datagen 启动入口**（`runDatagen` / `fabric-datagen`）
- **Fabric mod 的 JEI 插件**（`jei_mod_plugin` 入口点）—— 本层只调 `main` / `client`，
  所以桥接过来的 mod 不会出现在 JEI 里

### 5.6 特殊：双显卡机器

Sodium 装上后如果卡在 GPU 初始化、日志显示核显：

```
Sodium-GlSurface: OpenGL Renderer: Intel(R) UHD Graphics
Sodium-GlSurface: OpenGL Version: 3.3.0          ← 3.3 撑不住 26.3
```

把 `java.exe` 设到高性能 GPU（Windows）：

```powershell
$exe = "C:\Program Files\Java\latest\jdk-25\bin\java.exe"
$key = "HKCU:\SOFTWARE\Microsoft\DirectX\UserGpuPreferences"
Set-ItemProperty -Path $key -Name $exe -Value "GpuPreference=2;" -Type String
```

生效后日志应显示独显型号（如 `NVIDIA T1200 Laptop GPU`）。

---

## 6. 系统属性

`-Dmcloader.dual=true` 是总开关，不开的话 `premain` 直接 return，什么都不做。

### 6.1 必填

| 属性 | 典型值 | 作用 |
|---|---|---|
| `mcloader.dual` | `true` | 总开关 |
| `mcloader.fabricModsDir` | `mods` | FabricLoader 的 gameDir 推导来源（取它的父目录） |
| `mcloader.fabricModsJar.dir` | `mods` | 工具自己预读 mod 元数据的目录（Mixin / AW 用） |

### 6.2 可选

| 属性 | 默认 | 作用 |
|---|---|---|
| `mcloader.mixinRemap` | *(不设)* | 注入点重映射表的**覆盖路径**。表已打包进 jar，**正式启动不需要设**。只在开发期改了 `runtime/mixin-injection-remap.properties`、不想重新打包时用 |
| `mcloader.gameLayerInjectDisabled` | `false` | `true` 不把 Fabric jar 加进 game layer |
| `mcloader.registryBridgeDisabled` | `false` | `true` 关掉动态注册表桥 |

### 6.3 让位与禁用

| 属性 | 值格式 | 作用 |
|---|---|---|
| `mcloader.disabledMixinClasses` | `A,B,C` | 跳过的 mixin 类简单名。**追加在默认清单之后**，不是覆盖 |
| `mcloader.disabledAccessWidenerEntries` | `net/.../Biome#climateSettings,...` | 跳过的单条 AW 条目 |
| `mcloader.disabledAccessWideners` | `modId!path,modId!path` | 跳过整个 AW 文件 |
| `mcloader.optionalMixinConfigs` | `a.mixins.json,b.mixins.json` | 把整个配置降级为 `required:false`（单个 handler 失败只 WARN） |

### 6.4 诊断（**不要留在正式启动里**）

| 属性 | 作用 |
|---|---|
| `mcloader.mixinCollectErrors` | 所有 Fabric mixin 配置降级为可选，一次跑完拿**全部**悬空注入点清单。被抑制的 mixin 会留下半注入的目标类，**运行期行为不可信** |
| `mcloader.diag` | 打印 mixin 类节点改写的细节 |
| `mcloader.diagLookup` | 打印注入点重映射的查找过程 |
| `mcloader.diag.cable` | AE2 线缆模型探针（诊断几何丢失用） |
| `mcloader.diag.eventfactory` | `EventFactory` 方法表探针 |
| `mcloader.dumpDir` | 默认 `diag-classes`；dump 改写后的字节码 |
| `mcloader.probePack` | 探针：`Pack` 字段结构 |

### 6.5 开发期目录源（不用 jar）

| 属性 | 作用 |
|---|---|
| `mcloader.fabricMods.dir` | 每个子目录含 `fabric.mod.json` 就当 mod |
| `mcloader.accesswidener.dir` | 目录形式的 AW 源 |

---

## 7. 诊断与验证

### 7.1 注册表统计

进世界/服务端启动后会打一份一次性统计（`RegistryDump`，挂在 `MinecraftServer.tickServer`）：

```
[MCLoader/Compat] BLOCK              total=2144  minecraft=1286  modded: ae2=102, avaritia=31, cp_lib=178, millenaire=229, techreborn=318
[MCLoader/Compat] ITEM               total=3392  minecraft=1658  modded: ae2=364, avaritia=93, cp_lib=153, guideme=1, millenaire=400, techreborn=723
[MCLoader/Compat] RECIPE_SERIALIZER  total=70    minecraft=22    modded: ae2=12, avaritia=8, jei=2, techreborn=26
[MCLoader/Compat] RECIPE(recipe manager) total=5546  minecraft=2103  modded: ae2=504, avaritia=106, cp_lib=122, millenaire=106, techreborn=2605
[MCLoader/Compat] CREATIVE_TAB summary: total=22 visible=15
```

判断要点：

- `RECIPE_SERIALIZER` 里出现 `jei=2` → JEI 真的起来了（它注册了两个配方类别）
- 配方数看 `RECIPE(recipe manager)`，**不要看 `BuiltInRegistries.RECIPE`**（数据包驱动，永远是空的）

这是判断"Fabric mod 的内容到底有没有注册上"最快的手段。

### 7.2 离线校验器

`compat/verify-transform/Verify*.java` 是纯逻辑校验，不用启动游戏：

```bash
cd compat
CP="build/classes;lib/slf4j-api-2.0.16.jar;lib/gson-2.13.1.jar;lib/guava-33.4.8-jre.jar"
javac --release 25 -nowarn -cp "$CP" -d verify-transform/out verify-transform/Verify17.java
java -cp "verify-transform/out;$CP" Verify17 "../runtime/client/neoforge/mods"
```

| 校验器 | 检查内容 |
|---|---|
| `Verify15` | 创造页桥的 10 个方法是否全覆盖 |
| `Verify16` | AW 改挂后 owner 是否正确、语义是否保留 |
| `Verify17` | 双版本去重是否生效（自适应目录内容，不硬编码 mod 名单） |

### 7.3 修补第三方 mod 的数据

```bash
python runtime/tools/patch-mod-data.py \
  "runtime/client/neoforge/mods/SomeMod.jar" \
  "data/somemod/recipe/broken.json" \
  runtime/tools/somemod-broken.json
```

首次修改会把原 jar 备份成 `<jar>.orig`（已存在则不覆盖）。
数据包覆盖对**新世界**无效（`DataPacks.Enabled` 默认只有 `vanilla`），所以只能改 jar。

### 7.4 清理临时目录

`%TEMP%\mcloader-fabric-game-*` 是 jarjar 解包目录。正常退出会自动删，
但 `taskkill` 强杀时不删。工具每次启动会自动清理，也可手工清：

```powershell
$dirs = [System.IO.Directory]::GetDirectories($env:TEMP, "mcloader-fabric-game-*")
foreach ($d in $dirs) { try { [System.IO.Directory]::Delete($d, $true) } catch {} }
```

> 这些残留不只是垃圾——被 composite 误引用时会串版本（同一模块里同时出现本次和上次的临时目录）。

---

## 8. 常见故障速查

| 症状 | 处理 |
|---|---|
| `IllegalClassLoadError: Illegal classload request for accessor mixin ... has not been applied` | 把 accessor 类从 `disabledMixinClasses` 移除。accessor 不能靠"禁掉"来回避 |
| `IncompatibleClassChangeError: Conflicting default methods` | AW 改挂让 Fabric 接口成为 NeoForge 接口的父接口 |
| `NoClassDefFoundError: net/minecraft/...`，栈顶在工具自己的类里 | 把逻辑写进 **mixin 类**（由 TCL 加载，可见游戏类），不要拆成独立辅助类 |
| `@Overwrite is required by the parent configuration` | mixin 类里有和目标同名的私有方法 → 改名 |
| `ResolutionException: Modules X and Y export package ... to module minecraft` | 同一 mod 两版都被加进 game layer。搜 `Skipping Fabric build of` 确认让位是否生效 |
| `Fabric entrypoints failed for Object: [...]` | `fabric.modsFolder` 没指向暂存目录。搜 `Fabric mods staging` |
| `Mod xxx requires yyy ... Currently, yyy is not installed` | 缺硬依赖（如 JEI 需要 `mezz_config`）→ 补 jar，或挪到 `runtime/mods-hold/` |
| `Failed to parse <id> from pack mod/<mod>` | 先跑 `plain-run.sh` 确认是不是本层引入的；不是就用 §7.3 定点修补 |
| 服务端永远到不了 `Done (`，日志停在 mod 列表 | 搜 `IllegalClassLoadError` / `NoClassDefFoundError`；必要时 `mcloader.mixinCollectErrors=true` |
| **方块动态几何整块不可见**（无紫黑格、无报错、日志干净），典型 AE2 线缆 | 已于 v2 修复。若复现，确认 `mcloader-ffapi-renderer.mixins.json` 已注册 |
| 卡在 `MaterialBaker` 贴图警告后、日志静默、`jstack` attach 不上（`-1073740972`） | **不是烘焙**，是 OpenAL 打开音频设备卡住 → §4.3。`ALSOFT_DRIVERS=null` 必须设在 **shell 级** |
| 装了 Fabric mod 后崩：`NoSuchMethodError: EventFactory.create` / `KeyMappingRegistryImpl.onScreenKey` | 内嵌旧库覆盖了新版 → §5.2 搜 `dropping bundled` 确认仲裁生效 |
| Sodium 卡 GPU 初始化，日志显示 `Intel(R) UHD Graphics` / `OpenGL 3.3.0` | 双显卡用了核显 → §5.6 设 `GpuPreference=2` |
| `%TEMP%` 堆积大量 `mcloader-fabric-game-*` | 见 §7.4 |
| 启动慢 / 看起来卡住 | 见 [§4.4](#44-为什么慢)。**抓栈，不要猜** |

---

## 附录：目录结构

```
compat/                         兼容层源码（本工具）
  src/main/java/                Java 源码
  src/main/resources/           三个 ServiceLoader 注册文件 + 工具自有 mixin 配置
  lib/                          编译期依赖（ASM / Mixin / Gson / slf4j / Guava）
  build.sh                      编译 + 自测（对着 vendor/fml 的真实 SPI）
  build-tool.sh                 打 build/mcloader-compat-tool.jar
  verify-transform/             离线校验器（Verify2..Verify17）
runtime/
  client/neoforge/              客户端 gameDir（mods / config / logs / saves）
  client/fabric/                Fabric profile 用
  neoforge-server/              服务端 gameDir
    mcloader-run.sh             带兼容层启动服务端
    plain-run.sh                纯 NeoForge 对照组
  client/mcloader-client-run.py 带兼容层启动客户端
  client/cdb-quickplay.py       CDB 包裹 + 直接 quickPlay 进世界
  client/cdb-plain.py           纯 NeoForge 客户端对照组
  client/grab-stack.sh          启动后延迟抓 jstack
  artifacts/                    安装器与原版 jar
  tools/patch-mod-data.py       修补第三方 mod jar 里的单个数据文件
  tools/drop-bundled-libs.py    手工剔除 jar 内嵌库（工具已自动做，这个用于离线排查）
  mods-hold/                    临时停放"暂时不加载"的 jar
  mixin-injection-remap.properties  注入点重映射表事实来源
                                    （打包时复制进工具 jar，运行时优先用 jar 内那份）
vendor/                         上游源码只读副本（**不入 git**，用 scripts/fetch-vendor.sh 拉）
scripts/fetch-vendor.sh         按固定 commit 拉 vendor/（build.sh 需要其中的 fml）
docs/                           操作手册 + 原理说明 + 管线设计文档
```
