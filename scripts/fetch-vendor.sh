#!/usr/bin/env bash
# 按固定 commit 拉取 vendor/ 下的上游源码副本。
#
# 为什么需要这个脚本：vendor/ 不入版本库（69M，且含 LGPL 代码），
# 但 compat/build.sh 需要 vendor/fml 里的两个源码目录才能编译纯逻辑子集。
# 其余项目只在"查阅实现"时用得到，默认不拉。
#
# 用法：
#   bash scripts/fetch-vendor.sh              # 只拉 build.sh 必需的部分（fml）
#   bash scripts/fetch-vendor.sh all          # 拉全部（查实现用，约 69M）
#   bash scripts/fetch-vendor.sh fml ffapi    # 拉指定的
#
# 需要 git 和网络。用 --depth 1 时无法 checkout 任意 commit，
# 所以这里用完整 clone 后 checkout（首次较慢，之后走增量）。

set -euo pipefail

cd "$(dirname "$0")/.."

# 项目名|仓库地址|固定 commit|备注
REPOS=(
  "fml|https://github.com/neoforged/FancyModLoader.git|3e5644349890a764e200e26508fe1f0c890ae036|build.sh 必需（SPI + toposort 源码）"
  "fabric-api|https://github.com/FabricMC/fabric-api.git|4fffd971c6ff0fe9b73b3dab4581ffa1d39c7cd4|实现参考"
  "fabric-loader|https://github.com/FabricMC/fabric-loader.git|cb9523bc29ef775c50b6aef5e43bc56927cd8e67|实现参考"
  "ffapi|https://github.com/Sinytra/ForgifiedFabricAPI.git|5d3d09accc849d07af1fde29e0ae373cdd359e47|主要实现参考"
  "ffloader|https://github.com/Sinytra/ForgifiedFabricLoader.git|41d95140890c0e333d7b6e69ae33005fe98067e0|实现参考"
  "neoforge|https://github.com/neoforged/NeoForge.git|4dfee609dfebecf1200c29d5ef34674714955fb4|目标平台（LGPL-2.1）"
  "mixin|https://github.com/SpongePowered/Mixin.git|4053421aa10aaac6127d969028a29c94fe3054f6|字节码注入（MIT）"
  "modlauncher|https://github.com/MinecraftForge/ModLauncher.git|b5f35aa3d7a6369e13053b1fbb165796ab8b8bb1|FML 启动框架（LGPL-3.0）"
)

want_all=false
declare -a want=()
for arg in "$@"; do
  case "$arg" in
    all) want_all=true ;;
    *) want+=("$arg") ;;
  esac
done

# 没给参数时只拉 build.sh 必需的
if [ ${#want[@]} -eq 0 ] && [ "$want_all" = false ]; then
  want=("fml")
fi

fetch_one() {
  local name="$1" url="$2" commit="$3" note="$4"
  local dest="vendor/$name"

  if [ -d "$dest/.git" ]; then
    local cur
    cur=$(git -C "$dest" rev-parse HEAD 2>/dev/null || echo "")
    if [ "$cur" = "$commit" ]; then
      echo "  [skip] $name 已是 $commit"
      return 0
    fi
    echo "  [update] $name -> $commit"
    git -C "$dest" fetch --quiet origin "$commit" 2>/dev/null || git -C "$dest" fetch --quiet --all
    git -C "$dest" checkout --quiet "$commit"
    return 0
  fi

  if [ -e "$dest" ]; then
    echo "  [warn] $dest 存在但不是 git 仓库，跳过（手动处理后重试）" >&2
    return 1
  fi

  echo "  [clone] $name（$note）"
  mkdir -p vendor
  git clone --quiet "$url" "$dest"
  git -C "$dest" checkout --quiet "$commit"
}

echo "拉取 vendor/ 上游源码（固定 commit）"
failed=0
for entry in "${REPOS[@]}"; do
  IFS='|' read -r name url commit note <<< "$entry"
  if [ "$want_all" = true ]; then
    fetch_one "$name" "$url" "$commit" "$note" || failed=$((failed+1))
    continue
  fi
  for w in "${want[@]}"; do
    if [ "$w" = "$name" ]; then
      fetch_one "$name" "$url" "$commit" "$note" || failed=$((failed+1))
      break
    fi
  done
done

echo
if [ "$failed" -gt 0 ]; then
  echo "有 $failed 个仓库拉取失败，见上面的提示。" >&2
  exit 1
fi

echo "完成。现在可以运行："
echo "  bash compat/build.sh        # 纯逻辑子集 + 自测"
echo "  bash compat/build-tool.sh   # 打工具 jar（还需要先按 docs 装好游戏）"
echo
echo "注意：vendor/ 含 LGPL 代码（fml / neoforge / modlauncher），"
echo "      它们保留各自许可证，不进入本项目的发布产物。"
