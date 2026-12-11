#!/usr/bin/env bash
# 编译 + 自测。不依赖 Gradle / NeoForge 工程：直接对着 vendor/fml 里的真实 SPI 源码编译，
# 这样能保证 processor 的签名（runsBefore/runsAfter/ComputeFlags）确实对得上 26.3 的接口。
set -euo pipefail

cd "$(dirname "$0")"

FML_SPI="../vendor/fml/loader/src/main/java/net/neoforged/neoforgespi/transformation"
if [ ! -d "$FML_SPI" ]; then
  echo "missing $FML_SPI" >&2
  echo "  -> 先跑: bash scripts/fetch-vendor.sh" >&2
  exit 1
fi

# classpath 分隔符跨平台：Windows 用 ';'，其它平台用 ':'
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) SEP=';' ;;
  *) SEP=':' ;;
esac

# 纯逻辑子集只需要 compat/lib 下的 8 个 jar。
# 不挂 fabric-loader.jar：aw / mixin 两个包只依赖 NeoForge SPI（由 vendor/fml 源码编译而来）、
# ASM、Guava、slf4j，不引用 net.fabricmc 的任何类型。
# 这样 CI 在干净 clone 上就能跑，不需要先装游戏环境（runtime/ 不入库）。
CP="lib/asm-9.9.1.jar${SEP}lib/asm-tree-9.9.1.jar${SEP}lib/annotations-26.0.2.jar${SEP}lib/slf4j-api-2.0.16.jar${SEP}lib/guava-33.4.8-jre.jar${SEP}lib/jspecify-1.0.0.jar${SEP}lib/gson-2.13.1.jar${SEP}lib/sponge-mixin-0.17.5.jar"

FML_TOPOSORT="../vendor/fml/loader/src/main/java/net/neoforged/fml/loading/toposort"
if [ ! -d "$FML_TOPOSORT" ]; then
  echo "missing $FML_TOPOSORT" >&2
  echo "  -> 先跑: bash scripts/fetch-vendor.sh" >&2
  exit 1
fi

mkdir -p out

# 只编「纯逻辑」子集：aw / mixin 两个包都不引用游戏类，所以不需要 MC / NeoForge jar。
# 真正的 mixin 类在 dual / ffapi 下，它们要游戏类，归 build-tool.sh 编。
# 早先这里写的是 find src/main/java 全编，mixin 类一多就再也编不过了。
javac --release 25 -nowarn -cp "$CP" -d out \
  $(find "$FML_SPI" -name '*.java') \
  $(find "$FML_TOPOSORT" -name '*.java') \
  $(find src/main/java/dev/mcloader/compat/aw -name '*.java') \
  $(find src/main/java/dev/mcloader/compat/mixin -name '*.java')

echo "compiled $(find out -name '*.class' | wc -l) classes"

javac --release 25 -nowarn -cp "out${SEP}$CP" -d out \
  $(find src/test/java -name '*.java')

echo "running self-test"
java -cp "out${SEP}$CP" dev.mcloader.compat.aw.SelfTest

echo
echo "running ordering test"
java -cp "out${SEP}$CP" dev.mcloader.compat.aw.OrderingTest

echo
echo "running mixin bridge test"
java -cp "out${SEP}$CP" dev.mcloader.compat.mixin.BridgeTest
