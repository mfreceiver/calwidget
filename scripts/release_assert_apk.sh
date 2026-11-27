#!/usr/bin/env bash
# CalWidget APK 断言（骨架移植自 dshdroid scripts/release_assert_apk.sh，fail-closed 全硬门）：
#   apksigner: verify 通过 + 单一签名者 + 证书 SHA256 与钉定值一致 + 拒绝 debug 主体
#   aapt2 dump badging: package='cn.vectory.calwidget'、INTERNET 权限、versionName/versionCode 与期望一致
#   ABI: 恰为期望单集（release 仅 arm64-v8a）；aapt 与 ZIP lib/ 双向核对，拒绝 0 字节 .so
# 用法: scripts/release_assert_apk.sh <apk> <期望versionName> <期望versionCode> <期望证书SHA256> <期望ABI>
set -euo pipefail

if [[ $# -ne 5 ]]; then
  echo "用法: $0 <apk> <期望versionName> <期望versionCode> <期望证书SHA256> <期望ABI>" >&2
  exit 1
fi
APK_PATH=$1; EXPECT_NAME=$2; EXPECT_CODE=$3; EXPECT_SHA=$4; EXPECT_ABI=$5
EXPECT_PACKAGE='cn.vectory.calwidget'

if [[ -t 2 ]]; then
  C_RED=$'\033[31m'; C_GRN=$'\033[32m'; C_BLU=$'\033[34m'; C_RST=$'\033[0m'
else
  C_RED=""; C_GRN=""; C_BLU=""; C_RST=""
fi
fail() { echo "${C_RED}FAIL${C_RST} $1" >&2; exit 1; }
pass() { echo "${C_GRN}OK${C_RST}  $1"; }

[[ -f "$APK_PATH" ]] || fail "APK 不存在: $APK_PATH"

# ─── SDK 工具发现：local.properties sdk.dir → ANDROID_HOME → ~/Android/Sdk ──
REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
SDK_DIR=""
if [[ -f "$REPO_ROOT/local.properties" ]]; then
  SDK_DIR=$(sed -nE 's/^sdk\.dir=(.*)$/\1/p' "$REPO_ROOT/local.properties" | head -1)
fi
[[ -z "$SDK_DIR" && -n "${ANDROID_HOME:-}" ]] && SDK_DIR=$ANDROID_HOME
[[ -z "$SDK_DIR" ]] && SDK_DIR=$HOME/Android/Sdk
BT_DIR=$(ls -d "$SDK_DIR"/build-tools/* 2>/dev/null | sort -V | tail -1)
[[ -n "$BT_DIR" && -x "$BT_DIR/apksigner" && -x "$BT_DIR/aapt2" ]] \
  || fail "未找到 build-tools（SDK 发现链: local.properties → ANDROID_HOME → ~/Android/Sdk，当前 SDK_DIR=$SDK_DIR）"
APKSIGNER=$BT_DIR/apksigner
AAPT2=$BT_DIR/aapt2

# ─── 1. 签名断言 ─────────────────────────────────────────────────────────
"$APKSIGNER" verify "$APK_PATH" > /dev/null 2>&1 || fail "apksigner verify 未通过"
pass "apksigner verify 通过"

CERTS=$("$APKSIGNER" verify --print-certs "$APK_PATH" 2>/dev/null) || fail "apksigner --print-certs 失败"
SIGNER_LINES=$(grep -c '^Signer #[0-9]* certificate DN:' <<< "$CERTS" || true)
[[ "$SIGNER_LINES" -eq 1 ]] || fail "签名者数量必须恰为 1，实际: $SIGNER_LINES"

DN=$(sed -nE "s/^Signer #1 certificate DN: (.*)\$/\1/p" <<< "$CERTS")
DN_LC=${DN,,}
if [[ "$DN_LC" == *"cn=android debug"* ]]; then
  fail "拒绝 debug 签名主体: $DN"
fi

CERT_SHA=$(sed -nE 's/^Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)$/\1/p' <<< "$CERTS" | tr 'A-F' 'a-f')
[[ -n "$CERT_SHA" ]] || fail "无法提取签名证书 SHA256"
SHA_COUNT=$(grep -c '^Signer #1 certificate SHA-256 digest:' <<< "$CERTS" || true)
[[ "$SHA_COUNT" -eq 1 ]] || fail "SHA256 digest 行必须恰为 1，实际: $SHA_COUNT"
[[ "$CERT_SHA" == "${EXPECT_SHA,,}" ]] \
  || fail "签名证书 SHA256 不一致（实际 $CERT_SHA，期望 $EXPECT_SHA）"
pass "单一签名者、非 debug 主体、证书 SHA256 一致"

# ─── 2. badging 断言 ─────────────────────────────────────────────────────
BADGING=$("$AAPT2" dump badging "$APK_PATH" 2>/dev/null) || fail "aapt2 dump badging 失败"
FIRST_LINE=$(head -1 <<< "$BADGING")

PKG_NAME=$(sed -nE "s/^package: name='([^']+)'.*$/\1/p" <<< "$FIRST_LINE")
[[ "$PKG_NAME" == "$EXPECT_PACKAGE" ]] \
  || fail "包名不一致（实际 '$PKG_NAME'，期望 '$EXPECT_PACKAGE'）"

VERSION_NAME=$(sed -nE "s/^package:.*versionName='([^']+)'.*$/\1/p" <<< "$FIRST_LINE")
[[ "$VERSION_NAME" == "$EXPECT_NAME" ]] \
  || fail "versionName 不一致（实际 '$VERSION_NAME'，期望 '$EXPECT_NAME'）"

VERSION_CODE=$(sed -nE "s/^package:.*versionCode='([0-9]+)'.*$/\1/p" <<< "$FIRST_LINE")
[[ "$VERSION_CODE" == "$EXPECT_CODE" ]] \
  || fail "versionCode 不一致（实际 '$VERSION_CODE'，期望 '$EXPECT_CODE'）"

grep -q "^uses-permission: name='android.permission.INTERNET'$" <<< "$BADGING" \
  || fail "缺少 INTERNET 权限"
grep -q "^application-debuggable" <<< "$BADGING" && fail "release APK 不得可调试（application-debuggable）"
pass "package=$EXPECT_PACKAGE、INTERNET 权限、非 debuggable、versionName=$VERSION_NAME、versionCode=$VERSION_CODE"

# ─── 3. ABI 断言（aapt 与 ZIP 双向核对，恰为期望单集）────────────────────
ABI_RESULT=$(python3 - "$APK_PATH" "$AAPT2" "$EXPECT_ABI" <<'PYEOF'
import re, subprocess, sys, zipfile
apk, aapt, expect = sys.argv[1], sys.argv[2], sys.argv[3]
badging = subprocess.run([aapt, "dump", "badging", apk], capture_output=True, text=True).stdout
m = re.search(r"^native-code:(.*)$", badging, re.M)
aapt_abis = {t.strip().strip("'") for t in m.group(1).split()} if m else set()
with zipfile.ZipFile(apk) as z:
    so_files = [e for e in z.namelist()
                if e.startswith("lib/") and e.endswith(".so") and not e.endswith("/")]
    bad_sos = [e for e in so_files if z.getinfo(e).file_size == 0]
zip_abis = {e.split("/")[1] for e in so_files}
expect_set = {expect}
ok = True
def check(cond, msg):
    global ok
    if not cond:
        print(f"ABIFAIL: {msg}")
        ok = False
check(aapt_abis == expect_set, f"aapt native-code {sorted(aapt_abis)} != 期望 {sorted(expect_set)}")
check(zip_abis == expect_set, f"ZIP lib/ ABI {sorted(zip_abis)} != 期望 {sorted(expect_set)}")
check(len(so_files) > 0, "ZIP 中无任何 .so（native-code 断言要求非空）")
check(not bad_sos, f"0 字节 .so: {bad_sos}")
sys.exit(0 if ok else 1)
PYEOF
) || fail "ABI 断言失败（期望恰为 $EXPECT_ABI 单集）：
$ABI_RESULT"
pass "ABI 恰为 $EXPECT_ABI 单集（aapt 与 ZIP lib/ 一致）"

echo
echo "${C_GRN}全部断言通过${C_RST}: $(basename "$APK_PATH")"
