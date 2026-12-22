#!/usr/bin/env bash
# 准备内核源码：优先检出 jieluojun/mihomo Alpha 分支 tip 并应用补丁栈；
# 补丁栈在 tip 上无法应用时，回退到 patches/mihomo/KNOWN_GOOD 记录的已验证版本。
# 环境变量 MIHOMO_TIP 可覆盖 tip 解析结果（仅用于本地测试）。
set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

UPSTREAM=https://github.com/jieluojun/mihomo.git
GOOD="$(tr -d '[:space:]' < patches/mihomo/KNOWN_GOOD)"
[ -n "$GOOD" ] || { echo "::error::patches/mihomo/KNOWN_GOOD 为空" >&2; exit 1; }
TIP="${MIHOMO_TIP:-$(git ls-remote "$UPSTREAM" refs/heads/Alpha 2>/dev/null | awk '{print $1}' || true)}"

rm -rf mihomo
git init -q mihomo
git -C mihomo remote add origin "$UPSTREAM"

checkout_sha() {
  git -C mihomo fetch -q --depth=1 origin "$1" 2>/dev/null \
    || git -C mihomo fetch -q --depth=512 origin Alpha \
    || return 1
  git -C mihomo reset -q --hard 2>/dev/null || true
  git -C mihomo clean -qfdx
  git -C mihomo checkout -q -f --detach "$1"
}

apply_stack() {
  local p
  for p in "$ROOT"/patches/mihomo/[0-9]*.patch; do
    echo "Applying $(basename "$p") ..."
    git -C mihomo apply "$p" || git -C mihomo apply --3way "$p" || return 1
  done
}

if [ -n "$TIP" ] && checkout_sha "$TIP" && apply_stack; then
  SELECTED="$TIP"
else
  echo "::warning::Alpha tip ${TIP:-<无法解析>} 的补丁栈无法应用，回退到已知良好版本 $GOOD"
  checkout_sha "$GOOD" && apply_stack || { echo "::error::已知良好版本 $GOOD 也无法应用补丁栈" >&2; exit 1; }
  SELECTED="$GOOD"
fi

# 对齐 jieluojun/mihomo 官方命名；-ebpf-zero 直接写最终态，与运行时 constant/version.go 的结果一致。
SHA="$(git -C mihomo rev-parse --short HEAD)"
VERSION="alpha-smart-${SHA}-ebpf-zero"
echo "Kernel commit: $SELECTED"
echo "MIHOMO_VERSION=$VERSION"
if [ -n "${GITHUB_ENV:-}" ]; then echo "MIHOMO_VERSION=$VERSION" >> "$GITHUB_ENV"; fi
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  echo "- 内核 \`$VERSION\`（\`$SELECTED\`）" >> "$GITHUB_STEP_SUMMARY"
fi
