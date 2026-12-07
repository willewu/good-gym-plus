#!/usr/bin/env bash
# 拉取 RTMPose 模型并逐个用 git blob SHA 校验。
#
# 下载源优先级：
#   1) OpenMMLab 官方 ONNX SDK zip（本机实测约 4.4 MB/s），解包其中 end2end.onnx
#   2) gh-proxy 镜像 raw（国内可达，但单连接常只有几十 KB/s）
# 两个源的文件内容与上游 Good-GYM 完全一致，最终都以 git blob SHA 为准。
#
# 用法：
#   bash tools/fetch_models.sh                  # 补齐所有缺失的模型
#   bash tools/fetch_models.sh --only rtmpose-s # 只取某个文件（前缀匹配）
#
# 安全：每个文件有独立锁，禁止两个进程同时写同一个目标文件；
# 坏文件一律删掉重来，不做断点续传。
set -u
cd "$(dirname "$0")/.."
OM_BASE="https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/onnx_sdk"
MIRROR_BASE="https://gh-proxy.com/https://raw.githubusercontent.com/yo-WASSUP/Good-GYM/master/models"
mkdir -p models

declare -A EXPECT=(
  ["yolox_nano_8xb8-300e_humanart-40f6f0d0.onnx"]="f8372b315f8dda56f1830ed564db2c1ab5de1ccf"
  ["rtmpose-t_simcc-body7_pt-body7_420e-256x192-026a1439_20230504.onnx"]="7b0ba9f6c5129dc1bce2dbe48b0fea796970e642"
  ["rtmpose-s_simcc-body7_pt-body7_420e-256x192-acd4a1ef_20230504.onnx"]="484074be46b708d90c06c1b58cc418f6269cc88b"
  ["rtmpose-m_simcc-body7_pt-body7_420e-256x192-e48f03d0_20230504.onnx"]="99800164738d90c78002ba3c5939377856f12626"
)

verify() { [ -f "models/$1" ] && [ "$(git hash-object "models/$1" 2>/dev/null)" = "${EXPECT[$1]}" ]; }

extract_with_python() {
  local runner="$1" zip="$2" out="$3"
  "$runner" - "$zip" "$out" <<'PY'
import sys
import zipfile

src, dst = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as archive:
    names = [name for name in archive.namelist() if name.endswith('end2end.onnx')]
    if not names:
        sys.exit(2)
    with archive.open(names[0]) as source, open(dst, 'wb') as target:
        while True:
            block = source.read(1024 * 1024)
            if not block:
                break
            target.write(block)
PY
}

extract_onnx() {
  local zip="$1" out="$2"
  rm -f "$out"
  if command -v unzip >/dev/null 2>&1; then
    unzip -p "$zip" "*/end2end.onnx" > "$out" 2>/dev/null && [ -s "$out" ] && return 0
    rm -f "$out"
  fi
  if command -v py >/dev/null 2>&1; then
    extract_with_python py "$zip" "$out" && [ -s "$out" ] && return 0
    rm -f "$out"
  fi
  if command -v python3 >/dev/null 2>&1; then
    extract_with_python python3 "$zip" "$out" && [ -s "$out" ] && return 0
    rm -f "$out"
  fi
  return 1
}

ONLY=""
if [ "${1:-}" = "--only" ]; then ONLY="${2:-}"; fi

fail=0
for f in "${!EXPECT[@]}"; do
  [ -n "$ONLY" ] && case "$f" in *"$ONLY"*) ;; *) continue ;; esac

  if verify "$f"; then echo "已存在且校验通过，跳过: $f"; continue; fi

  lock="models/.$f.lock"
  if ! mkdir "$lock" 2>/dev/null; then
    echo "另一个进程正在下载 $f，本次跳过"; continue
  fi
  trap 'rm -f "models/.$f.tmp" "models/.$f.zip"; rmdir "$lock" 2>/dev/null' EXIT

  rm -f "models/$f" "models/.$f.tmp" "models/.$f.zip"
  zip_url="$OM_BASE/${f%.onnx}.zip"
  fetched=0

  # 1) OpenMMLab 官方 zip（快）
  for attempt in 1 2; do
    echo "--- [$f] OpenMMLab zip 第 $attempt 次 ---"
    if curl -fsSL --retry 3 --retry-delay 2 --retry-all-errors \
        --max-time 600 -o "models/.$f.zip" "$zip_url" \
        && extract_onnx "models/.$f.zip" "models/.$f.tmp" \
        && mv "models/.$f.tmp" "models/$f" \
        && verify "$f"; then
      echo "  OK $(stat -c%s "models/$f") 字节（OpenMMLab）"
      fetched=1
      break
    fi
    echo "  zip 下载/解包/校验失败，当前 $(stat -c%s "models/$f" 2>/dev/null || echo 0) 字节"
    rm -f "models/$f" "models/.$f.tmp"
  done
  rm -f "models/.$f.zip" "models/.$f.tmp"

  # 2) 镜像 raw 兜底
  if [ "$fetched" != 1 ]; then
    for attempt in 1 2 3; do
      echo "--- [$f] 镜像 raw 第 $attempt 次 ---"
      curl -fsSL --retry 6 --retry-delay 3 --retry-all-errors -o "models/$f" "$MIRROR_BASE/$f" \
        || echo "  curl 非零退出"
      if verify "$f"; then
        echo "  OK $(stat -c%s "models/$f") 字节（镜像）"
        fetched=1
        break
      fi
      echo "  校验未通过（当前 $(stat -c%s "models/$f" 2>/dev/null || echo 0) 字节）"
    done
  fi

  if [ "$fetched" != 1 ]; then
    rm -f "models/$f"
    echo "  放弃 $f"
    fail=1
  fi
  rmdir "$lock" 2>/dev/null; trap - EXIT
done

echo "=== 汇总 ==="
for f in "${!EXPECT[@]}"; do
  if verify "$f"; then echo "OK   $f"; else echo "MISS $f"; fi
done
[ "$fail" = 0 ] && echo "ALL_VERIFIED" || echo "SOME_FAILED"
exit "$fail"
