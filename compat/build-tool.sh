#!/usr/bin/env bash
# 把 compat 模块打成一个独立的启动期工具 jar。
#
# 它不是 mod：
#   - 没有 neoforge.mods.toml，不放进 mods/ 目录
#   - 不产生 ModContainer，不进 mod 列表，不参与依赖解析
#   - 通过 FML 自己开放的 ServiceLoader 扩展点被加载（TCL = 启动类加载器）
#
# 两种用法（任选其一）：
#   java -javaagent:mcloader-compat-tool.jar ... 启动 NeoForge
#   java -cp "mcloader-compat-tool.jar:<原有启动classpath>" ... 启动 NeoForge
set -euo pipefail

cd "$(dirname "$0")"

if [ ! -d out ]; then
  echo "out/ is missing; run 'bash build.sh' first" >&2
  exit 1
fi

JAR="$(command -v jar || true)"
if [ -z "$JAR" ]; then
  JAR="/c/Program Files/Java/latest/jdk-27/bin/jar"
fi

CP="out;lib/asm-9.9.1.jar;lib/asm-tree-9.9.1.jar;lib/annotations-26.0.2.jar;lib/slf4j-api-2.0.16.jar;lib/guava-33.4.8-jre.jar;lib/jspecify-1.0.0.jar;lib/gson-2.13.1.jar;lib/sponge-mixin-0.17.5.jar;../runtime/artifacts/fabric-loader.jar"
# FFAPI 移植的 menu mixin 编译依赖（只用于编译，不进 jar）：
#   menu-api   —— Fabric ExtendedMenuProvider/ExtendedMenuType/FabricMenuProvider
#   mc patch   —— ServerPlayer/MenuProvider/SimpleMenuProvider 等游戏类
#   neoforge   —— IMenuProviderExtension
#   mixinextras —— @Local sugar
MENU_API="../runtime/fabric-api-extracted/fabric-menu-api-v1-2.0.34+ed66f0a35d.jar"
RENDERING_API="../runtime/fabric-api-extracted/fabric-rendering-v1-27.3.4+12f409e25d.jar"
# 创造页签桥：FabricCreativeModeInventoryScreen 接口（只用于编译，不进 jar）
CREATIVE_TAB_API="../runtime/fabric-api-extracted/fabric-creative-tab-api-v1-5.0.25+12f409e25d.jar"
# Block/BlockState 接口冲突桥：FabricBlock / FabricBlockState（只用于编译，不进 jar）
BLOCK_API="../runtime/fabric-api-extracted/fabric-block-api-v1-3.1.3+12f409e25d.jar"
# 模型 codec 串接：Fabric 的 CustomUnbakedBlockStateModel 等（只用于编译，不进 jar）
MODEL_LOADING_API="../runtime/fabric-api-extracted/fabric-model-loading-api-v1-8.1.4+54bb04825d.jar"
MC_PATCHED="../runtime/neoforge-server/libraries/net/neoforged/minecraft-server-patched/26.3.0.119/minecraft-server-patched-26.3.0.119.jar"
MC_CLIENT_PATCHED="../runtime/client/neoforge/libraries/net/neoforged/minecraft-client-patched/26.3.0.119/minecraft-client-patched-26.3.0.119.jar"
NEO_UNIVERSAL="../runtime/neoforge-server/libraries/net/neoforged/neoforge/26.3.0.119/neoforge-26.3.0.119-universal.jar"
NEO_BUS="../runtime/client/neoforge/libraries/net/neoforged/bus/8.0.5/bus-8.0.5.jar"
NEO_LOADER="../runtime/client/neoforge/libraries/net/neoforged/fancymodloader/loader/12.0.17/loader-12.0.17.jar"
MIXINEXTRAS="../runtime/.fabric/processedMods/mixinextras-0.5.5-cd81fe35163f5828.jar"
AUTHLIB="../runtime/neoforge-server/libraries/com/mojang/authlib/10.0.77/authlib-10.0.77.jar"
FASTUTIL="../runtime/neoforge-server/libraries/it/unimi/dsi/fastutil/8.5.18/fastutil-8.5.18.jar"
DFU="../runtime/neoforge-server/libraries/com/mojang/datafixerupper/10.0.21/datafixerupper-10.0.21.jar"
CP="$CP;$MENU_API;$RENDERING_API;$CREATIVE_TAB_API;$BLOCK_API;$MODEL_LOADING_API;$MC_PATCHED;$MC_CLIENT_PATCHED;$NEO_UNIVERSAL;$NEO_BUS;$NEO_LOADER;$MIXINEXTRAS;$AUTHLIB;$FASTUTIL;$DFU"

# 不删除旧目录：编译产物按类名覆盖即可，避免批量删除触发安全策略。
mkdir -p build/classes

# 只编译本模块；FML SPI / Mixin / Gson / slf4j 都由运行时提供，不进 jar
javac --release 25 -nowarn -cp "$CP" -d build/classes \
  $(find src/main/java -name '*.java')

# 三个 ServiceLoader 注册文件 + 工具自有 mixin 配置
cp -R src/main/resources/META-INF build/classes/
cp -R src/main/resources/*.json build/classes/ 2>/dev/null || true

# ── 注入点重映射表：打包进 jar ────────────────────────────────────────────────
# 以前这张表只存在于 runtime/mixin-injection-remap.properties，启动时必须额外传
#   -Dmcloader.mixinRemap=<绝对路径>
# 忘了传、路径写错、换机器，都会静默退化成空表：101 条 @At 改挂全部失效，
# Fabric mixin 大面积悬空，症状散落在各处，极难归因。
# 现在打进 jar，运行时用 getResourceAsStream("/mcloader-injection-remap.properties") 读，
# 零配置即可用。-D 仍然保留，作为开发期覆盖（改表后不用重新打包）。
#
# 唯一事实来源仍是 runtime/ 下那份，这里只做同步，避免出现两份不同步的表。
REMAP_SRC="../runtime/mixin-injection-remap.properties"
rm -f build/classes/mcloader-injection-remap.properties
if [ -f "$REMAP_SRC" ]; then
  cp "$REMAP_SRC" build/classes/mcloader-injection-remap.properties
  echo "bundled remap table: $(grep -vcE '^\s*#|^\s*$' "$REMAP_SRC") rule(s)"
else
  echo "WARNING: $REMAP_SRC not found — the jar will start with an EMPTY remap table." >&2
  echo "         All @At remaps will be disabled; Fabric mixins may fail to apply." >&2
fi

"$JAR" --create --file build/mcloader-compat-tool.jar \
  --manifest agent-manifest.txt \
  -C build/classes .

echo
echo "built: $(pwd)/build/mcloader-compat-tool.jar"
echo "entries in jar:"
"$JAR" --list --file build/mcloader-compat-tool.jar | grep -E "META-INF/services|ToolAgent.class" | sed 's/^/  /'
