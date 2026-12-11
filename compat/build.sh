#!/usr/bin/env bash
# 编译 + 自测。不依赖 Gradle / NeoForge 工程：直接对着 vendor/fml 里的真实 SPI 源码编译，
# 这样能保证 processor 的签名（runsBefore/runsAfter/ComputeFlags）确实对得上 26.3 的接口。
set -euo pipefail

cd "$(dirname "$0")"

FML_SPI="../vendor/fml/loader/src/main/java/net/neoforged/neoforgespi/transformation"
if [ ! -d "$FML_SPI" ]; then
  echo "missing $FML_SPI — run from the repo that has vendor/ populated" >&2
  exit 1
fi

CP="lib/asm-9.9.1.jar;lib/asm-tree-9.9.1.jar;lib/annotations-26.0.2.jar;lib/slf4j-api-2.0.16.jar;lib/guava-33.4.8-jre.jar;lib/jspecify-1.0.0.jar;lib/gson-2.13.1.jar;lib/sponge-mixin-0.17.5.jar;../runtime/artifacts/fabric-loader.jar"

FML_TOPOSORT="../vendor/fml/loader/src/main/java/net/neoforged/fml/loading/toposort"
if [ ! -d "$FML_TOPOSORT" ]; then
  echo "missing $FML_TOPOSORT" >&2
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

javac --release 25 -nowarn -cp "out;$CP" -d out \
  $(find src/test/java -name '*.java')

echo "running self-test"
java -cp "out;$CP" dev.mcloader.compat.aw.SelfTest

echo
echo "running ordering test"
java -cp "out;$CP" dev.mcloader.compat.aw.OrderingTest

echo
echo "running mixin bridge test"
java -cp "out;$CP" dev.mcloader.compat.mixin.BridgeTest
