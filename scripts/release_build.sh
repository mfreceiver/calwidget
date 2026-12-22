#!/usr/bin/env bash
# CalWidget 发版唯一入口（本地构建 + 归档/tag + 可选 GitHub Releases 对外发布）。流程骨架学习自 dshdroid
# scripts/release_build.sh，按本项目（无 mTLS PKI、单 arm64 产物）裁剪，保留其全部硬纪律：
#   - 版本经 CALW_VERSION_NAME 传给 Gradle（缺省 fallback 0.1.0 / versionCode 100，**fallback 产物不可发出**）；
#     versionCode 公式的唯一来源是 app/build.gradle.kts——脚本不镜像公式，一律从产物 manifest 读取后与基线比对
#   - 签名凭据唯一来源 `pass android/release-shared/*`（跨应用统一 key，alias=release）；不读环境变量、不读
#     gradle.properties、不落盘；keytool 现场校验 keystore 可读、alias 存在、证书 SHA256 与钉定值一致
#   - 发版阻断清单 scripts/release-blockers.txt：git 门禁后、任何构建/归档/发布前读取；存在任一有效行或
#     文件缺失即非零退出；无绕过开关，只能在解除原因的同一提交里删/改清单行
#   - 版本唯一性（本地/远端 tag + release/ 产物）与单调性（v* tag ⊆ 版本历史基线；新版本名 > 基线最大值；
#     产物 versionCode > 基线最大 code）均 fail-closed
#   - 非 --allow-dirty 模式：固定构建输入 S=HEAD、S^{tree}，从 S 的独立检出目录构建并同次跑完整验证门禁
#     （--no-build-cache：:core:test :app:testDebugUnitTest :app:assembleRelease :app:lintDebug），
#     证据落 gitignored log/release-evidence/<时间戳>-<版本>/；产物经 release_assert_apk.sh 全断言
#   - 归档 release/CalWidget-<版本>.apk + 同名 notes（取自 CHANGELOG.md 该版本小节）+ SHA256SUMS（只留最新）
#   - 版本历史 scripts/release-version-history.txt 追加一行 + 基线 commit「chore(release): record versionCode N for X.Y.Z」
#     + annotated tag vX.Y.Z（注释 = notes + 来源证明块）；中途失败按所有权回滚（只回滚本次创建的对象）
#   - --publish：push main+tag（固定 OID）→ GitHub Release（token 经 gh auth token 现取，只走 curl -K - 配置流，
#     绝不进 argv/环境）→ 只上传本次 APK 单个文件 → 全量对账；--publish-only 不构建，校验 tag/归档完整后幂等重发
# 用法: scripts/release_build.sh <X.Y.Z> [--allow-dirty|--publish|--publish-only]
#   --allow-dirty:  仅构建验证（沿用活动工作树；不归档/不 tag/不发布/不写来源记录；与发布模式互斥）
#   --publish:      构建+归档+tag 后立即对外发布（要求干净树、main 分支）
#   --publish-only: 不构建：校验 HEAD 对应 tag 与 release/ 归档完整后仅发布（幂等重试）
set -euo pipefail

# ─── 入口守卫：只允许正常执行（禁止 source / stdin / 管道；脚本身份必须是 <repo>/scripts/release_build.sh）──
if (return 0 2>/dev/null); then
  echo "FAIL 禁止 source 方式调用 release_build.sh（请直接执行或 bash <路径>）" >&2; return 1
fi
_guard_fail() { echo "FAIL $1" >&2; exit 1; }
_BS_DECL=$(declare -p BASH_SOURCE 2>/dev/null || true)
case "$_BS_DECL" in "declare -a BASH_SOURCE="*) ;; *) _guard_fail "BASH_SOURCE 不是原生数组（疑似环境导入/伪造，或 stdin 方式调用）" ;; esac
[[ ${#BASH_SOURCE[@]} -ge 1 && -n "${BASH_SOURCE[0]:-}" ]] || _guard_fail "禁止 stdin/管道方式调用（BASH_SOURCE 为空）"
if [[ "$0" == */* || -e "$0" ]]; then _ZERO_FILE=$0; else _ZERO_FILE=$(command -v -- "$0" 2>/dev/null) || _guard_fail "无法解析 \$0=$0"; fi
[[ "${BASH_SOURCE[0]}" -ef "$_ZERO_FILE" ]] || _guard_fail "BASH_SOURCE[0] 与 \$0 不是同一文件（疑似身份伪造）"
command -v realpath > /dev/null 2>&1 || _guard_fail "缺少 realpath（fail-closed）"
_SRC_LEX=$(realpath -m -s -- "${BASH_SOURCE[0]}") || _guard_fail "无法规范化入口路径"
case "$_SRC_LEX" in /dev/*|/proc/*) _guard_fail "禁止 stdin/管道方式调用（入口 → $_SRC_LEX）" ;; esac
SCRIPT_REAL=$(readlink -f -- "${BASH_SOURCE[0]}") && [[ -f "$SCRIPT_REAL" ]] || _guard_fail "无法解析脚本真实路径"
unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_INDEX_FILE GIT_CEILING_DIRECTORIES
REPO_ROOT=$(cd "$(dirname "$SCRIPT_REAL")/.." && pwd) || _guard_fail "无法定位仓库根"
[[ "$SCRIPT_REAL" -ef "$REPO_ROOT/scripts/release_build.sh" ]] || _guard_fail "脚本身份校验失败：$SCRIPT_REAL 不是 \$REPO_ROOT/scripts/release_build.sh"
_GIT_TOP=$(git -C "$REPO_ROOT" rev-parse --show-toplevel 2>/dev/null) || _guard_fail "$REPO_ROOT 不在 Git 工作树内（fail-closed）"
[[ "$(cd "$_GIT_TOP" && pwd -P)" == "$(cd "$REPO_ROOT" && pwd -P)" ]] || _guard_fail "脚本所在仓库根不是 Git 顶层：禁止嵌套发行布局"
cd "$REPO_ROOT"

# ─── 常量 ─────────────────────────────────────────────────────────────────
RELEASE_DIR="$REPO_ROOT/release"
OUT_APK="$REPO_ROOT/app/build/outputs/apk/release/app-release.apk"
BLOCKERS_FILE="$REPO_ROOT/scripts/release-blockers.txt"
GATE_SCRIPT="$REPO_ROOT/scripts/verify_release_gate.py"
HISTORY_FILE="$REPO_ROOT/scripts/release-version-history.txt"
ASSERT_SCRIPT="$REPO_ROOT/scripts/release_assert_apk.sh"
CHANGELOG_FILE="$REPO_ROOT/CHANGELOG.md"
EVIDENCE_ROOT="$REPO_ROOT/log/release-evidence"
# 钉定签名证书 SHA256：跨应用统一 key ~/.android/app-release-shared.keystore alias=release（与 dshdroid 同一把）。
# 签名身份若变更，必须人工确认后更新此值。
PINNED_CERT_SHA256="a29cedb9af4ff4bbb80704cf60f476539281a3aeb30d3aa2adbcd660a83b0498"
EXPECTED_KEY_ALIAS="release"
PASS_PREFIX="android/release-shared"
GATE_TASKS=(:core:test :app:testDebugUnitTest :app:assembleRelease :app:lintDebug)
GATE_FLAGS=(--no-configuration-cache --no-build-cache --rerun-tasks --console=plain)

# ─── 可配置项（环境变量 > ~/.config/calwidget/release.conf > 内置默认）──────────────────────────
RELEASE_CONF=${CALW_RELEASE_CONF:-$HOME/.config/calwidget/release.conf}
_conf_value() { [[ -f "$RELEASE_CONF" ]] || return 0; sed -nE "s/^$1=(.*)\$/\1/p" "$RELEASE_CONF" | head -1; }
_pick() { local v="${!1:-}"; [[ -n "$v" ]] || v="$(_conf_value "$2")"; [[ -n "$v" ]] || v="$3"; printf '%s' "$v"; }
CALW_JAVA_HOME=$(_pick CALW_JAVA_HOME CALW_JAVA_HOME /opt/jdks/jdk-21.0.13+9)
CALW_GITHUB_REPO=$(_pick CALW_GITHUB_REPO CALW_GITHUB_REPO mfreceiver/calwidget)
WORK_DIR_PARENT=$(_pick CALW_WORK_DIR CALW_WORK_DIR "")
WORK_DIR=""            # 本次私有子目录（mktemp -d），退出只清这一个
CHECKOUT_DIR=""        # 独立检出目录（非 --allow-dirty），退出时 git worktree remove
LOCK_FD=""

# ─── 输出 ─────────────────────────────────────────────────────────────────
if [[ -t 2 ]]; then C_RED=$'\033[31m'; C_GRN=$'\033[32m'; C_YEL=$'\033[33m'; C_BLU=$'\033[34m'; C_RST=$'\033[0m'
else C_RED=""; C_GRN=""; C_YEL=""; C_BLU=""; C_RST=""; fi
log()  { echo "${C_BLU}>>>${C_RST} $1"; }
warn() { echo "${C_YEL}WARN${C_RST} $1" >&2; }
pass() { echo "${C_GRN}OK${C_RST}  $1"; }

# ─── 事务所有权（只回滚本次创建的对象；发布阶段失败不回滚，--publish-only 幂等重试）──────────────
TX_ARCHIVED=()        # 本次创建的 release/ 文件
TX_COMMIT=""          # 本次创建的基线 commit OID
TX_COMMIT_PARENT=""
TX_TAG=""             # 本次创建的 tag 名
TX_TAG_OBJ=""         # 本次创建的 annotated tag 对象 OID
TX_TAG_COMMIT=""      # tag 指向的 commit OID（--publish 与 --publish-only 共用）
TX_ACTIVE=0

rollback_partial_tx() {
  (( TX_ACTIVE )) || return 0
  TX_ACTIVE=0
  echo "${C_YEL}>>> 回滚本次半事务（只动本次创建的对象）${C_RST}" >&2
  if [[ -n "$TX_TAG" ]]; then
    local cur_obj; cur_obj=$(git rev-parse -q --verify "refs/tags/$TX_TAG" 2>/dev/null || true)
    if [[ -z "$cur_obj" ]]; then warn "回滚: tag $TX_TAG 已不存在（外部删除？），保留现场"
    elif [[ "$cur_obj" == "$TX_TAG_OBJ" ]]; then
      git tag -d "$TX_TAG" >/dev/null 2>&1 && warn "回滚: 已删除本次创建的 tag $TX_TAG" || warn "回滚: tag $TX_TAG 删除失败，保留现场"
    else warn "回滚: tag $TX_TAG 已被外部改动（对象 $cur_obj ≠ 本次 $TX_TAG_OBJ），不删除、保留现场"; fi
  fi
  if [[ -n "$TX_COMMIT" ]]; then
    local head; head=$(git rev-parse HEAD 2>/dev/null || true)
    local dirty; dirty=$(git status --porcelain 2>/dev/null || echo "unknown")
    if [[ "$head" == "$TX_COMMIT" && -z "$dirty" ]]; then
      # 带旧值校验的原子 ref 更新：HEAD 仍是本次基线 commit 且树干净才退回父提交
      if git update-ref -m "calwidget release rollback" refs/heads/main "$TX_COMMIT_PARENT" "$TX_COMMIT" 2>/dev/null; then
        warn "回滚: 基线 commit $TX_COMMIT 已撤回，main → $TX_COMMIT_PARENT"
      else warn "回滚: main ref 更新失败（竞争/钩子拒绝），基线 commit 不自动回退（保留现场）"; fi
    else warn "回滚: HEAD≠本次基线 commit 或树不干净，基线 commit 不自动回退（绝不覆盖用户数据）"; fi
  fi
  local f
  for f in "${TX_ARCHIVED[@]:-}"; do
    [[ -n "$f" && -e "$f" ]] || continue
    rm -f -- "$f" && warn "回滚: 已移除本次归档 $(basename "$f")" || warn "回滚: 移除归档失败 $f（保留现场）"
  done
  [[ -d "$RELEASE_DIR" ]] && rm -f -- "$RELEASE_DIR/SHA256SUMS"
}
fail() { echo "${C_RED}FAIL${C_RST} $1" >&2; rollback_partial_tx; exit 1; }

cleanup() {
  local rc=$?
  if [[ -n "$CHECKOUT_DIR" && -d "$CHECKOUT_DIR" ]]; then
    git worktree remove --force "$CHECKOUT_DIR" >/dev/null 2>&1 || git worktree prune
  fi
  if [[ -n "$WORK_DIR" && -d "$WORK_DIR" ]]; then rm -rf -- "$WORK_DIR"; fi
  if [[ -n "$LOCK_FD" ]]; then eval "exec ${LOCK_FD}>&-"; fi
  exit "$rc"
}
trap cleanup EXIT
ensure_work_dir() {
  [[ -n "$WORK_DIR" ]] && return 0
  local parent="${WORK_DIR_PARENT:-${TMPDIR:-/tmp}}"
  mkdir -p "$parent" || fail "无法创建工作目录父路径: $parent"
  WORK_DIR=$(mktemp -d "$parent/calwidget-release.XXXXXX") || fail "mktemp 私有工作目录失败"
  log "本次私有工作目录: $WORK_DIR（退出时清理）"
}
sha256_of() { sha256sum -- "$1" | awk '{print $1}'; }

# ═══ 0. 参数 ═════════════════════════════════════════════════════════════════
VERSION_NAME=""; ALLOW_DIRTY=0; PUBLISH=0; PUBLISH_ONLY=0; REARCHIVE=0
while (( $# )); do
  case "$1" in
    --allow-dirty) ALLOW_DIRTY=1 ;;
    --publish) PUBLISH=1 ;;
    --publish-only) PUBLISH_ONLY=1; PUBLISH=1 ;;
    -h|--help) sed -n '2,30p' "$SCRIPT_REAL"; exit 0 ;;
    -*) fail "未知参数: $1（用法: scripts/release_build.sh <X.Y.Z> [--allow-dirty|--publish|--publish-only]）" ;;
    *) [[ -z "$VERSION_NAME" ]] || fail "多余的位置参数: $1"; VERSION_NAME=$1 ;;
  esac
  shift
done
[[ "$VERSION_NAME" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "版本号必须为严格 X.Y.Z（got '${VERSION_NAME:-<空>}'）"
if (( (ALLOW_DIRTY && PUBLISH) )); then fail "--allow-dirty 与发布模式互斥"; fi
if (( PUBLISH_ONLY && ALLOW_DIRTY )); then fail "--publish-only 与 --allow-dirty 互斥"; fi
TAG_NAME="v$VERSION_NAME"
APK_NAME="CalWidget-$VERSION_NAME.apk"
NOTES_NAME="CalWidget-$VERSION_NAME.md"
MODE_DESC="构建+归档+tag"; (( ALLOW_DIRTY )) && MODE_DESC="仅构建验证（--allow-dirty）"; (( PUBLISH_ONLY )) && MODE_DESC="仅发布（--publish-only）"; (( PUBLISH && ! PUBLISH_ONLY )) && MODE_DESC="构建+归档+tag+发布（--publish）"
log "CalWidget $VERSION_NAME  模式: $MODE_DESC"

# ═══ 1. JDK / SDK 工具 ═══════════════════════════════════════════════════════
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" ]]; then
  [[ -x "$CALW_JAVA_HOME/bin/java" ]] || fail "未找到 JDK（JAVA_HOME 无效且 CALW_JAVA_HOME=$CALW_JAVA_HOME 不可用）"
  export JAVA_HOME="$CALW_JAVA_HOME"
fi
export PATH="$JAVA_HOME/bin:$PATH"
log "JDK: $JAVA_HOME"
SDK_DIR=""
[[ -f "$REPO_ROOT/local.properties" ]] && SDK_DIR=$(sed -nE 's/^sdk\.dir=(.*)$/\1/p' "$REPO_ROOT/local.properties" | head -1)
[[ -z "$SDK_DIR" && -n "${ANDROID_HOME:-}" ]] && SDK_DIR=$ANDROID_HOME
[[ -z "$SDK_DIR" ]] && SDK_DIR=$HOME/Android/Sdk
BT_DIR=$(ls -d "$SDK_DIR"/build-tools/* 2>/dev/null | sort -V | tail -1)
[[ -n "$BT_DIR" && -x "$BT_DIR/aapt2" && -x "$BT_DIR/apksigner" ]] || fail "未找到 build-tools（SDK_DIR=$SDK_DIR）"
AAPT2="$BT_DIR/aapt2"
KEYTOOL="$JAVA_HOME/bin/keytool"
apk_field() { local field=$1 apk=$2; sed -nE "s/^package:.*${field}='([^']+)'.*$/\1/p" <<< "$("$AAPT2" dump badging "$apk" 2>/dev/null | head -1)"; }

# ═══ 2. 归档锁（串行化同仓库发版）═══════════════════════════════════════════
exec 9> "$REPO_ROOT/.git/calwidget-release.lock"
LOCK_FD=9
flock -n 9 || fail "另一个 release_build.sh 正在运行（锁 .git/calwidget-release.lock）"

# ═══ 3. 签名凭据：只从 pass 取（禁交互、超时即失败），keytool 现场校验身份 ════════════════════
log "签名凭据（pass $PASS_PREFIX/*）"
type -P pass >/dev/null 2>&1 || fail "未找到 pass 命令：签名凭据只能取自 pass $PASS_PREFIX/*"
pass_of() { timeout 15 pass show "$PASS_PREFIX/$1" </dev/null 2>/dev/null | head -1; }
KS_PATH=$(pass_of store-file); KS_PASS=$(pass_of store-password); KS_ALIAS=$(pass_of key-alias); KEY_PASS=$(pass_of key-password)
[[ -n "$KS_PATH" && -n "$KS_PASS" && -n "$KS_ALIAS" && -n "$KEY_PASS" ]] \
  || fail "pass $PASS_PREFIX/{store-file,store-password,key-alias,key-password} 取值不全（pass 未解锁或条目缺失）"
[[ "$KS_ALIAS" == "$EXPECTED_KEY_ALIAS" ]] || fail "pass key-alias='$KS_ALIAS' ≠ 期望 '$EXPECTED_KEY_ALIAS'"
[[ -f "$KS_PATH" ]] || fail "keystore 不存在: $KS_PATH"
KS_SHA=$(KEYSTORE_PASS="$KS_PASS" "$KEYTOOL" -list -v -keystore "$KS_PATH" -storepass:env KEYSTORE_PASS -alias "$KS_ALIAS" 2>/dev/null \
  | sed -nE 's/^\s*SHA256:\s*(.*)$/\1/p' | head -1 | tr -d ':' | tr 'A-F' 'a-f') \
  || fail "keytool 校验失败：keystore 不可读 / 口令错误 / alias '$KS_ALIAS' 不存在"
[[ "$KS_SHA" == "$PINNED_CERT_SHA256" ]] \
  || fail "keystore 证书 SHA256 与钉定值不一致（实际 $KS_SHA，期望 $PINNED_CERT_SHA256）——签名身份已变，必须人工确认后更新钉定值"
pass "keystore 可读、alias=$KS_ALIAS、证书 SHA256 与钉定值一致"
export CALW_KEYSTORE="$KS_PATH" CALW_KEYSTORE_PASSWORD="$KS_PASS" CALW_KEY_ALIAS="$KS_ALIAS" CALW_KEY_PASSWORD="$KEY_PASS"
export CALW_VERSION_NAME="$VERSION_NAME"
export ANDROID_SERIAL=emulator-5554   # 项目规则：所有 Gradle 调用显式绑定模拟器序列号

# ═══ 4. git 门禁 ═══════════════════════════════════════════════════════════
log "git 门禁"
BRANCH=$(git symbolic-ref --short -q HEAD 2>/dev/null || echo "")
[[ "$BRANCH" == "main" ]] || fail "必须在 main 分支发版（当前: ${BRANCH:-<游离 HEAD>}）"
if ! git rev-parse -q --verify HEAD >/dev/null 2>&1; then
  (( ALLOW_DIRTY )) || fail "仓库尚无提交，无法固定构建输入"
  warn "main 尚无任何提交：--allow-dirty 仅做构建验证，不宣称任何 commit 归属"
fi
GIT_STATUS=$(git status --porcelain)
if [[ -n "$GIT_STATUS" ]] && (( PUBLISH )); then
  echo "$GIT_STATUS" | head -5 >&2; fail "工作树不干净：发布（--publish/--publish-only）不允许脏树"
fi
if [[ -n "$GIT_STATUS" ]] && (( ! ALLOW_DIRTY )); then
  echo "$GIT_STATUS" | head -5 >&2; fail "工作树不干净。--allow-dirty 仅限构建验证（不归档/不打 tag）"
fi
S_COMMIT=""; S_TREE=""
if (( ! ALLOW_DIRTY )); then
  S_COMMIT=$(git rev-parse HEAD) || fail "仓库尚无提交，无法固定构建输入"
  S_TREE=$(git rev-parse 'HEAD^{tree}') || fail "无法解析 HEAD^{tree}"
  log "固定构建输入: S=$S_COMMIT tree=$S_TREE"
else
  warn "--allow-dirty：沿用活动工作树，不写来源记录、不宣称任何 commit 归属"
fi
pass "分支 main${GIT_STATUS:+（脏树，--allow-dirty）}"

# ═══ 5. 发版阻断清单（fail-closed；所有模式生效；无绕过开关）═══════════════════════════════════
log "发版阻断清单检查"
python3 "$GATE_SCRIPT" blockers "$BLOCKERS_FILE" || fail "发版阻断清单未通过（fail-closed）"
pass "无阻断项"

# ═══ 6. 版本唯一性 + 单调性（fail-closed，含远端查询失败）══════════════════════════════════════
# --publish-only 面向的是已由构建型模式打好 tag/归档的版本，唯一性与单调性已在该次运行中验证过，
# 其证据改由第 12 节的 tag/归档/来源记录一致性校验提供，这里跳过（否则会被"tag 已存在"误拦）。
if (( PUBLISH_ONLY )); then
  BEST_VER=""; BEST_CODE=0
else
log "版本唯一性检查: $VERSION_NAME"
git rev-parse -q --verify "refs/tags/$TAG_NAME" >/dev/null 2>&1 && fail "本地 tag $TAG_NAME 已存在（构建型模式禁止同版本重出）"
REMOTE_TAGS=$(timeout 30 git ls-remote --tags origin "refs/tags/$TAG_NAME" 2>&1) \
  || fail "查询远端 tag 失败（origin 不可达/网络错误，fail-closed 拒绝发版）"
[[ -z "$REMOTE_TAGS" ]] || fail "远端 origin 已存在 tag $TAG_NAME"
[[ -e "$RELEASE_DIR/$APK_NAME" ]] && fail "release/ 已有该版本产物: $APK_NAME"
[[ -e "$RELEASE_DIR/$NOTES_NAME" ]] && fail "release/ 已有该版本 notes: $NOTES_NAME"
pass "tag $TAG_NAME 本地/远端均不存在，release/ 无该版本产物"

log "版本单调性预检（版本名）"
TAG_LISTING=$(git for-each-ref --format='%(refname:short)' 'refs/tags/v*' 2>/dev/null || true)
if [[ ! -s "$HISTORY_FILE" && -n "$TAG_LISTING" ]]; then
  fail "存在历史 tag 但 $(basename "$HISTORY_FILE") 缺失/为空，单调性无法验证（fail-closed）"
fi
BEST_VER=""; BEST_CODE=0
while read -r code ver _; do
  [[ -n "${code:-}" ]] || continue
  [[ "$code" =~ ^[0-9]+$ && "$ver" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "版本历史格式非法: '$code $ver'（期望 '<versionCode> <X.Y.Z>'）"
  (( code > BEST_CODE )) && BEST_CODE=$code
  if [[ -z "$BEST_VER" || "$(printf '%s\n%s\n' "$BEST_VER" "$ver" | sort -V | tail -1)" == "$ver" ]]; then BEST_VER=$ver; fi
done < <(grep -vE '^\s*(#|$)' "$HISTORY_FILE" 2>/dev/null || true)
for t in $TAG_LISTING; do
  v=${t#v}
  grep -qE "^[0-9]+[[:space:]]+$v([[:space:]]|$)" "$HISTORY_FILE" 2>/dev/null \
    || fail "tag $t 对应版本 $v 不在版本历史基线中（fail-closed，单调性证据链断裂）"
done
if [[ -n "$BEST_VER" ]]; then
  if [[ "$VERSION_NAME" == "$BEST_VER" ]]; then
    # 同版本只在"从未发布"时允许重新归档：上面已保证 tag 本地/远端均不存在；版本历史不重复追加（第 11 节）
    grep -qE "^[0-9]+[[:space:]]+$VERSION_NAME([[:space:]]|$)" "$HISTORY_FILE" || fail "版本历史缺少 $VERSION_NAME 的基线行，无法判定同版本重归档"
    REARCHIVE=1
    log "版本 $VERSION_NAME 已在历史基线中（versionCode $BEST_CODE）：本次为未发布版本的重新归档（tag 本地/远端均不存在）"
  else
    [[ "$(printf '%s\n%s\n' "$BEST_VER" "$VERSION_NAME" | sort -V | tail -1)" == "$VERSION_NAME" ]] \
      || fail "版本回退/重复: 候选 $VERSION_NAME 不大于基线最高 $BEST_VER（versionCode 会不再单调）"
    log "基线最高版本: $BEST_VER（versionCode $BEST_CODE）"
  fi
else
  log "首版发版（无历史基线）"
fi
pass "版本单调性预检通过"

# ═══ 7. notes 必须已写入 CHANGELOG（强制变更日志纪律；--allow-dirty 仅告警）═════════════════════
# 兼容 Keep a Changelog 两种标题：`## [X.Y.Z]` 与 `## [X.Y.Z] - YYYY-MM-DD`
extract_notes() {
  awk -v tag="## [$VERSION_NAME]" '
    !insec && ($0 == tag || index($0, tag " - ") == 1) { insec = 1; next }
    insec && /^## \[/ { exit }
    insec { print }
  ' "$CHANGELOG_FILE" | sed -e :a -e '/^\n*$/{$d;N;ba' -e '}'
}
NOTES=$(extract_notes)
if [[ -z "${NOTES//[[:space:]]/}" ]]; then
  if (( ALLOW_DIRTY )); then warn "CHANGELOG.md 缺少 '## [$VERSION_NAME]' 小节（正式发版前必须补齐）"; NOTES="(未提供)"; else fail "CHANGELOG.md 缺少 '## [$VERSION_NAME]' 小节：请先写变更日志"; fi
fi
fi  # ! PUBLISH_ONLY（第 6–7 节结束）

if (( ! PUBLISH_ONLY )); then   # --publish-only 不构建、不归档：只校验既有 tag/归档并发布（第 12 节）
# ═══ 8. 构建 + 完整验证门禁 ═══════════════════════════════════════════════════
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
EVIDENCE_DIR="$EVIDENCE_ROOT/$STAMP-$VERSION_NAME"
mkdir -p "$EVIDENCE_ROOT"
mkdir "$EVIDENCE_DIR" || fail "无法创建本次独立证据目录: $EVIDENCE_DIR"
BUILD_LOG="$EVIDENCE_DIR/gradle.log"
INCLUDED_LOG="$EVIDENCE_DIR/gradle-build-logic.log"
if (( ALLOW_DIRTY )); then
  log "构建（--allow-dirty：活动工作树）: ${GATE_TASKS[*]}"
  BUILD_ROOT="$REPO_ROOT"
  INPUT_BASE=()
  WORKTREE_BASE=$(git rev-parse -q --verify HEAD || true)
  [[ -z "$WORKTREE_BASE" ]] || INPUT_BASE=(--base "$WORKTREE_BASE")
  python3 "$GATE_SCRIPT" inputs --root "$BUILD_ROOT" "${INPUT_BASE[@]}" \
    --manifest "$EVIDENCE_DIR/build-inputs.jsonl" || fail "无法记录活动工作树的构建输入"
else
  ensure_work_dir
  CHECKOUT_DIR="$WORK_DIR/checkout"
  log "创建独立检出 S=$S_COMMIT → $CHECKOUT_DIR"
  git worktree add --detach "$CHECKOUT_DIR" "$S_COMMIT" >/dev/null 2>&1 || fail "git worktree add 失败"
  [[ -f "$REPO_ROOT/local.properties" ]] && cp -- "$REPO_ROOT/local.properties" "$CHECKOUT_DIR/local.properties"
  BUILD_ROOT="$CHECKOUT_DIR"
fi
log "验证架构依赖与基线"
( cd "$BUILD_ROOT" && python3 scripts/verify_arch_guard.py --check-baseline-tightness --verify-links ) \
  > "$EVIDENCE_DIR/arch-guard.log" 2>&1 || fail "架构守卫失败（$EVIDENCE_DIR/arch-guard.log）"
log "验证发版门禁脚本"
PYTHONDONTWRITEBYTECODE=1 python3 "$BUILD_ROOT/scripts/verify_release_gate.py" self-test "$BUILD_ROOT/scripts" \
  > "$EVIDENCE_DIR/gate-self-test.log" 2>&1 || fail "发版门禁自测失败（$EVIDENCE_DIR/gate-self-test.log）"
# 构建前移除固定输出，杜绝沿用上一次的报告和 APK。
log "清空 core / app / build-logic 测试、lint 和 release APK 输出"
python3 "$BUILD_ROOT/scripts/verify_release_gate.py" clean-outputs "$BUILD_ROOT" \
  || fail "无法清空旧构建输出"
log "一次调度 Gradle（${GATE_FLAGS[*]}）: ${GATE_TASKS[*]}"
set +e
( cd "$BUILD_ROOT" && ./gradlew "${GATE_FLAGS[@]}" "${GATE_TASKS[@]}" ) > "$BUILD_LOG" 2>&1
RC=$?
set -e
printf '%s\n' "$RC" > "$EVIDENCE_DIR/gradle.exit"
if (( RC != 0 )); then
  grep -E 'BUILD|FAILED|^e: |FAILURE|What went wrong|tests completed' "$BUILD_LOG" | tail -30 >&2 || true
  fail "验证门禁/构建失败（rc=$RC，完整日志 $BUILD_LOG）"
fi
# 单独调度 included build，保留各自的本次执行证据。
log "构建逻辑测试（独立 included build，${GATE_FLAGS[*]}）: ./gradlew -p build-logic test"
set +e
( cd "$BUILD_ROOT" && ./gradlew "${GATE_FLAGS[@]}" -p build-logic test ) > "$INCLUDED_LOG" 2>&1
RC=$?
set -e
printf '%s\n' "$RC" > "$EVIDENCE_DIR/gradle-build-logic.exit"
if (( RC != 0 )); then
  grep -E 'BUILD|FAILED|^e: |FAILURE|What went wrong|tests completed' "$INCLUDED_LOG" | tail -30 >&2 || true
  fail "build-logic 测试失败（rc=$RC，完整日志 $INCLUDED_LOG）"
fi
python3 "$BUILD_ROOT/scripts/verify_release_gate.py" reports --root "$BUILD_ROOT" \
  --main-log "$BUILD_LOG" --included-log "$INCLUDED_LOG" --summary "$EVIDENCE_DIR/summary.txt" \
  || fail "验证报告未通过（$EVIDENCE_DIR）"
if (( ALLOW_DIRTY )); then
  printf 'source: working-tree base=%s inputs=build-inputs.jsonl\n' "${WORKTREE_BASE:-unborn}" >> "$EVIDENCE_DIR/summary.txt"
else
  printf 'source: commit=%s tree=%s\n' "$S_COMMIT" "$S_TREE" >> "$EVIDENCE_DIR/summary.txt"
fi
pass "门禁通过（$(cat "$EVIDENCE_DIR/summary.txt" | tr '\n' ' ')证据: $EVIDENCE_DIR）"

# ═══ 9. 产物即真值：从 manifest 读取版本，全断言 ═════════════════════════════════════════════
if (( ALLOW_DIRTY )); then OUT_APK="$REPO_ROOT/app/build/outputs/apk/release/app-release.apk"; else OUT_APK="$BUILD_ROOT/app/build/outputs/apk/release/app-release.apk"; fi
[[ -f "$OUT_APK" ]] || fail "未找到 release APK: $OUT_APK"
APK_VER=$(apk_field versionName "$OUT_APK"); APK_CODE=$(apk_field versionCode "$OUT_APK")
[[ "$APK_VER" == "$VERSION_NAME" ]] || fail "产物 versionName '$APK_VER' ≠ 请求 '$VERSION_NAME'（fallback 产物不可发出）"
[[ "$APK_CODE" =~ ^[0-9]+$ ]] || fail "无法读取产物 versionCode"
[[ "$APK_VER/$APK_CODE" != "0.1.0/100" ]] || fail "fallback 产物不可发出"
if (( APK_CODE <= BEST_CODE )); then
  (( REARCHIVE )) && [[ "$APK_CODE" == "$BEST_CODE" ]] || fail "产物 versionCode $APK_CODE 不大于基线最高 $BEST_CODE（回退）"
fi
APK_SHA=$(sha256_of "$OUT_APK")
log "产物: versionName=$APK_VER versionCode=$APK_CODE sha256=$APK_SHA"
"$ASSERT_SCRIPT" "$OUT_APK" "$VERSION_NAME" "$APK_CODE" "$PINNED_CERT_SHA256" "arm64-v8a" || fail "APK 断言未通过"
printf 'apk: versionName=%s versionCode=%s sha256=%s\n' "$APK_VER" "$APK_CODE" "$APK_SHA" >> "$EVIDENCE_DIR/summary.txt"

if (( ALLOW_DIRTY )); then
  echo
  pass "--allow-dirty 构建验证通过（未归档、未打 tag、未发布）: $OUT_APK"
  log "SHA256 $APK_SHA"
  exit 0
fi

# ═══ 10. 归档（同文件系统私有写 + link 原子排他挂牌）+ notes + SHA256SUMS（只留最新）═══════════
TX_ACTIVE=1
atomic_place() {  # atomic_place <src> <dst>：目标存在即失败（排他创建，无半文件）
  local src=$1 dst=$2 tmp
  if ln -- "$src" "$dst" 2>/dev/null; then return 0; fi
  [[ -e "$dst" ]] && fail "原子挂牌失败（目标已存在）: $dst"
  # 跨文件系统（如工作目录在 tmpfs）无法硬链接：先在同文件系统写入私有临时文件，再用 link 排他挂牌；调用方随后按 sha256 复核字节
  tmp=$(mktemp "$(dirname -- "$dst")/.calw-place.XXXXXX") || fail "mktemp 失败: $(dirname -- "$dst")"
  if ! cp -- "$src" "$tmp"; then rm -f -- "$tmp"; fail "复制到归档目录失败: $src"; fi
  if ! ln -- "$tmp" "$dst" 2>/dev/null; then rm -f -- "$tmp"; fail "原子挂牌失败（目标存在？）: $dst"; fi
  rm -f -- "$tmp"
}
mkdir -p "$RELEASE_DIR"
log "归档 $APK_NAME"
atomic_place "$OUT_APK" "$RELEASE_DIR/$APK_NAME"
TX_ARCHIVED+=("$RELEASE_DIR/$APK_NAME")   # 仅在挂牌成功后登记，回滚才不会误删既有归档
log "归档 $NOTES_NAME"
printf '%s\n' "$NOTES" > "$WORK_DIR/$NOTES_NAME"
atomic_place "$WORK_DIR/$NOTES_NAME" "$RELEASE_DIR/$NOTES_NAME"
TX_ARCHIVED+=("$RELEASE_DIR/$NOTES_NAME")
[[ "$(sha256_of "$RELEASE_DIR/$APK_NAME")" == "$APK_SHA" ]] || fail "归档后 APK 字节与断言时不一致"
# 闭窗前复核：主工作树仍干净且 HEAD 仍为 S（归档期间外部改动则中止）
[[ "$(git rev-parse HEAD)" == "$S_COMMIT" && -z "$(git status --porcelain)" ]] || fail "归档期间 HEAD/工作树被外部改动，中止"

log "清理旧版本产物（只留最新）"
for f in "$RELEASE_DIR"/CalWidget-*.{apk,md}; do
  [[ -e "$f" ]] || continue
  case "$f" in "$RELEASE_DIR/$APK_NAME"|"$RELEASE_DIR/$NOTES_NAME") continue ;; esac
  rm -f -- "$f"
done
( cd "$RELEASE_DIR" && printf '%s  %s\n' "$(sha256_of "$APK_NAME")" "$APK_NAME" "$(sha256_of "$NOTES_NAME")" "$NOTES_NAME" > SHA256SUMS )
pass "release/ 就绪: $(ls "$RELEASE_DIR" | tr '\n' ' ')"

# ═══ 11. 版本历史 + 基线 commit + annotated tag（来源证明）═════════════════════════════════════
log "版本历史基线 + commit"
if (( REARCHIVE )); then
  grep -qE "^$APK_CODE[[:space:]]+$VERSION_NAME([[:space:]]|$)" "$HISTORY_FILE" || fail "同版本重归档：历史基线行 '$APK_CODE $VERSION_NAME' 缺失/不一致"
  git commit -q --allow-empty -m "chore(release): record versionCode $APK_CODE for $VERSION_NAME (re-archive)" \
    || fail "版本历史基线 commit 失败（检查 git user.name/user.email）"
else
  printf '%s %s\n' "$APK_CODE" "$VERSION_NAME" >> "$HISTORY_FILE"
  [[ "$(tail -1 "$HISTORY_FILE")" == "$APK_CODE $VERSION_NAME" ]] || fail "版本历史追加后校验失败"
  git add -- scripts/release-version-history.txt
  git commit -q -m "chore(release): record versionCode $APK_CODE for $VERSION_NAME" || fail "版本历史基线 commit 失败（检查 git user.name/user.email）"
fi
TX_COMMIT=$(git rev-parse HEAD); TX_COMMIT_PARENT=$(git rev-parse HEAD~1)
[[ "$TX_COMMIT_PARENT" == "$S_COMMIT" ]] || fail "基线 commit 父提交 ≠ S（HEAD 在 commit 时被推进）"
[[ -z "$(git status --porcelain)" ]] || fail "基线 commit 后工作树不干净"
pass "基线 commit $TX_COMMIT（父 = S）"

log "创建 annotated tag $TAG_NAME"
PROVENANCE=$(cat <<EOF

---- CalWidget-Release-Provenance-V1 ----
commit: $S_COMMIT
tree: $S_TREE
variant: release
version-name: $VERSION_NAME
version-code: $APK_CODE
apk-sha256: $APK_SHA
keystore-cert-sha256: $PINNED_CERT_SHA256
abi: arm64-v8a
gate: ${GATE_TASKS[*]} + build-logic:test (${GATE_FLAGS[*]})
evidence: log/release-evidence/$(basename "$EVIDENCE_DIR") (gitignored, local only)
EOF
)
TX_TAG="$TAG_NAME"
# cleanup=whitespace：只修剪首尾空行，不用默认的 strip——strip 会把 notes 里以 `#` 开头的
# `### Changed` 等小节标题当注释删掉，而 release 正文正是取自 tag 注释
git tag -a --cleanup=whitespace "$TAG_NAME" -m "$NOTES
$PROVENANCE" "$TX_COMMIT" || { TX_TAG=""; fail "annotated tag 创建失败"; }
TX_TAG_OBJ=$(git rev-parse "refs/tags/$TAG_NAME")
[[ "$(git rev-parse "$TAG_NAME^{commit}")" == "$TX_COMMIT" ]] || fail "tag 未指向基线 commit"
TX_TAG_COMMIT="$TX_COMMIT"
git cat-file -p "$TX_TAG_OBJ" | grep -q 'CalWidget-Release-Provenance-V1' || fail "tag 注释缺少来源证明块"
# 闭窗前复核归档身份/字节与 SHA256SUMS
( cd "$RELEASE_DIR" && sha256sum -c --quiet SHA256SUMS ) || fail "SHA256SUMS 复核失败"
pass "tag $TAG_NAME → $TX_COMMIT（对象 $TX_TAG_OBJ），归档与 SHA256SUMS 一致"
TX_ACTIVE=0

if (( ! PUBLISH )); then
  echo; pass "完成: $RELEASE_DIR/$APK_NAME  tag $TAG_NAME（未发布；对外发布用 --publish-only）"; exit 0
fi

fi  # ! PUBLISH_ONLY（第 8–11 节结束）

# ═══ 12. 对外发布（GitHub Releases）：push 固定 OID → release → 只传 APK → 对账 ════════════════
if (( PUBLISH_ONLY )); then
  log "--publish-only：校验 HEAD 对应 tag 与归档完整（不构建）"
  TX_COMMIT=$(git rev-parse HEAD)
  TX_TAG="$TAG_NAME"
  TX_TAG_OBJ=$(git rev-parse -q --verify "refs/tags/$TAG_NAME") || fail "本地 tag $TAG_NAME 不存在"
  TX_TAG_COMMIT=$(git rev-parse "$TX_TAG^{commit}")
  TX_COMMIT_PARENT=$(git rev-parse "$TX_TAG_COMMIT~1")
  if [[ "$TX_TAG_COMMIT" != "$TX_COMMIT" ]]; then
    # 允许 tag 之后仅有不影响产物的提交（scripts/、docs/、根目录 *.md）；其余情况拒绝，避免发布的 APK 与 main 顶端产品源码不一致
    git merge-base --is-ancestor "$TX_TAG_COMMIT" "$TX_COMMIT" || fail "tag $TX_TAG 不是 HEAD 的祖先"
    NON_PRODUCT=$(git diff --name-only "$TX_TAG_COMMIT" "$TX_COMMIT" | grep -vE '^(scripts/|docs/|[^/]+\.md$)' || true)
    [[ -z "$NON_PRODUCT" ]] || fail "tag $TX_TAG 不指向 HEAD，且其后的提交改动了产物相关文件: $(echo "$NON_PRODUCT" | tr '\n' ' ')"
    log "tag 指向 HEAD 的祖先；其后仅有 scripts/docs/*.md 提交（不影响产物）"
  fi
  git cat-file -p "$TX_TAG_OBJ" | grep -q 'CalWidget-Release-Provenance-V1' || fail "tag 缺少来源证明记录（旧归档不补造、不移 tag）"
  PROV_COMMIT=$(git cat-file -p "$TX_TAG_OBJ" | sed -nE 's/^commit: ([0-9a-f]{40})$/\1/p')
  [[ "$(git rev-parse "$TX_TAG_COMMIT~1")" == "$PROV_COMMIT" ]] || fail "基线 commit 父提交 ≠ tag 记录的 S"
  APK_SHA=$(git cat-file -p "$TX_TAG_OBJ" | sed -nE 's/^apk-sha256: ([0-9a-f]{64})$/\1/p')
  APK_CODE=$(git cat-file -p "$TX_TAG_OBJ" | sed -nE 's/^version-code: ([0-9]+)$/\1/p')
  TAG_VERSION=$(git cat-file -p "$TX_TAG_OBJ" | sed -nE 's/^version-name: ([0-9]+\.[0-9]+\.[0-9]+)$/\1/p')
  [[ "$TAG_VERSION" == "$VERSION_NAME" && "$APK_CODE" =~ ^[0-9]+$ ]] || fail "tag 记录的版本名或 versionCode 无效"
  [[ -f "$RELEASE_DIR/$APK_NAME" ]] || fail "归档缺失: release/$APK_NAME"
  [[ "$VERSION_NAME/$APK_CODE" != "0.1.0/100" ]] || fail "fallback 产物不可发出"
  [[ "$(sha256_of "$RELEASE_DIR/$APK_NAME")" == "$APK_SHA" ]] || fail "归档 APK 字节与 tag 记录不一致"
  ( cd "$RELEASE_DIR" && sha256sum -c --quiet SHA256SUMS ) || fail "SHA256SUMS 复核失败"
  "$ASSERT_SCRIPT" "$RELEASE_DIR/$APK_NAME" "$TAG_VERSION" "$APK_CODE" "$PINNED_CERT_SHA256" "arm64-v8a" \
    || fail "归档 APK 与 tag 版本不一致或 APK 断言失败"
  ensure_work_dir
  git show "$TX_TAG_COMMIT:scripts/release-version-history.txt" > "$WORK_DIR/tagged-history.txt" \
    || fail "无法从 tag 提交 $TX_TAG_COMMIT 读取版本历史"
  git show "$TX_COMMIT:scripts/release-version-history.txt" > "$WORK_DIR/pending-history.txt" \
    || fail "无法从待推送提交 $TX_COMMIT 读取版本历史"
  python3 "$GATE_SCRIPT" history --tagged "$WORK_DIR/tagged-history.txt" \
    --pending "$WORK_DIR/pending-history.txt" --version-name "$TAG_VERSION" --version-code "$APK_CODE" \
    || fail "待推送提交 $TX_COMMIT 的版本历史未通过"
  pass "tag/归档/来源记录与待推送版本历史一致"
fi
# 两种发布模式均复核最终待推提交的阻断清单。
ensure_work_dir
FINAL_BLOCKERS_FILE="$WORK_DIR/release-blockers.txt"
git show "$TX_COMMIT:scripts/release-blockers.txt" > "$FINAL_BLOCKERS_FILE" \
  || fail "无法从待推送提交 $TX_COMMIT 读取 scripts/release-blockers.txt（fail-closed）"
python3 "$GATE_SCRIPT" blockers "$FINAL_BLOCKERS_FILE" \
  || fail "待推送提交 $TX_COMMIT 的阻断清单未通过（fail-closed）"
pass "待推送提交 $TX_COMMIT 无阻断项"
log "发布: push main($TX_COMMIT) + tag $TAG_NAME（固定 OID）"
timeout 120 git push origin "$TX_COMMIT:refs/heads/main" || fail "git push origin main 失败"
timeout 120 git push origin "$TX_TAG_OBJ:refs/tags/$TAG_NAME" || fail "git push origin $TAG_NAME（固定 tag 对象）失败"
REMOTE_MAIN=$(timeout 30 git ls-remote origin refs/heads/main 2>/dev/null | awk '{print $1}') || fail "发布后远端 main 查询失败"
[[ "$REMOTE_MAIN" == "$TX_COMMIT" ]] || fail "远端 main=$REMOTE_MAIN ≠ $TX_COMMIT"
REMOTE_TAG=$(timeout 30 git ls-remote --tags origin "refs/tags/$TAG_NAME^{}" 2>/dev/null | awk '{print $1}') || fail "发布后远端 tag 查询失败"
[[ "$REMOTE_TAG" == "$TX_TAG_COMMIT" ]] || fail "远端 tag $TAG_NAME（解引用）=$REMOTE_TAG ≠ $TX_TAG_COMMIT"
pass "远端 main=$TX_COMMIT，tag $TAG_NAME → $TX_TAG_COMMIT"

ensure_work_dir
# 凭据先于任何 API 写获取：token 只经 `gh auth token` 现取（禁交互、15s 超时），只走 curl -K - 配置流，绝不进 argv/环境
type -P gh >/dev/null 2>&1 || fail "未找到 gh：GitHub 发布凭据唯一来源为 gh auth token（请先 gh auth login）"
G_TOKEN=$(GH_PROMPT_DISABLED=1 timeout 15 gh auth token </dev/null 2>/dev/null) || fail "GitHub 凭据缺失/超时（gh auth token 15s 内未非交互返回 token）"
[[ -n "$G_TOKEN" ]] || fail "GitHub 凭据为空（gh auth token）"
# token 经 curl -K - 配置流传入（配置语法转义反斜杠与双引号），绝不进 argv/环境
curl_config() { local t; t=${G_TOKEN//\\/\\\\}; t=${t//\"/\\\"}; printf 'header = "Authorization: Bearer %s"\n' "$t"; }
API="https://api.github.com/repos/$CALW_GITHUB_REPO"
UPLOAD_API="https://uploads.github.com/repos/$CALW_GITHUB_REPO"
github() {  # github <method> <url> [curl 额外参数…] → 设置 HTTP 与 BODY 文件
  local method=$1 url=$2; shift 2
  local rc=0
  HTTP=$(curl_config | curl -K - -sS -m 300 -o "$WORK_DIR/body.json" -w '%{http_code}' -X "$method" \
    -H 'Accept: application/vnd.github+json' -H 'X-GitHub-Api-Version: 2022-11-28' "$@" "$url") || rc=$?
  [[ $rc -eq 0 ]] || { cat "$WORK_DIR/body.json" >&2 2>/dev/null; fail "GitHub $method $url 失败（curl rc=$rc, HTTP=${HTTP:-n/a}）"; }
  BODY="$WORK_DIR/body.json"
}
github GET "$API/releases/tags/$TAG_NAME"
if [[ "$HTTP" == "200" ]]; then
  REL_ID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$BODY")
  log "GitHub release 已存在（id=$REL_ID）→ 复用"
elif [[ "$HTTP" == "404" ]]; then
  # 请求体 body = tag 注释去掉来源块（即 CHANGELOG notes）
  python3 - "$WORK_DIR/create.json" "$TAG_NAME" "$TX_TAG_OBJ" <<'PYEOF' || fail "生成 release 请求体失败"
import json, subprocess, sys
out, tag, tag_obj = sys.argv[1:4]
msg = subprocess.run(["git", "cat-file", "-p", tag_obj], capture_output=True, text=True, check=True).stdout
body = msg.split("\n\n", 1)[1] if "\n\n" in msg else msg
body = body.split("\n---- CalWidget-Release-Provenance-V1 ----")[0].strip()
json.dump({"tag_name": tag, "name": f"CalWidget {tag.lstrip('v')}", "draft": False, "prerelease": False, "body": body},
          open(out, "w", encoding="utf-8"), ensure_ascii=False)
PYEOF
  github POST "$API/releases" -H 'Content-Type: application/json' -d @"$WORK_DIR/create.json"
  [[ "$HTTP" == "201" ]] || { cat "$BODY" >&2; fail "GitHub release 创建失败（HTTP $HTTP）"; }
  REL_ID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$BODY")
  log "GitHub release 已创建（id=$REL_ID）"
else
  cat "$BODY" >&2; fail "GitHub release 查询失败（HTTP $HTTP）"
fi
# 资产：硬红线——只上传本次版本 APK 单个文件；先查是否已存在（幂等）
github GET "$API/releases/$REL_ID/assets?per_page=100"
if python3 - "$BODY" "$APK_NAME" <<'PYEOF'
import json, sys
names = [a["name"] for a in json.load(open(sys.argv[1]))]
sys.exit(0 if sys.argv[2] in names else 1)
PYEOF
then
  warn "资产 $APK_NAME 已存在于 release（幂等跳过上传）"
else
  log "上传资产 $APK_NAME（仅此一个文件）"
  github POST "$UPLOAD_API/releases/$REL_ID/assets?name=$APK_NAME" \
    -H 'Content-Type: application/vnd.android.package-archive' --data-binary "@$RELEASE_DIR/$APK_NAME"
  [[ "$HTTP" == "201" ]] || { cat "$BODY" >&2; fail "资产上传失败（HTTP $HTTP）"; }
fi
# 对账：release 的 tag/资产名与字节数必须与本地归档一致（GitHub 返回 sha256 摘要时一并比对）；不得有多余资产
github GET "$API/releases/$REL_ID"
python3 - "$BODY" "$TAG_NAME" "$TX_COMMIT" "$APK_NAME" "$RELEASE_DIR/$APK_NAME" <<'PYEOF' || fail "发布后对账失败"
import hashlib, json, os, sys
rel = json.load(open(sys.argv[1])); tag = sys.argv[2]; apk_name = sys.argv[4]; apk_path = sys.argv[5]
assets = rel.get("assets") or []
names = [a["name"] for a in assets]
ok = True
def check(c, m):
    global ok
    if not c: print("RECONCILE-FAIL:", m); ok = False
check(rel.get("tag_name") == tag, f"tag_name {rel.get('tag_name')} != {tag}")
check(len(assets) == 1 and names == [apk_name], f"资产必须恰为 [{apk_name}]，实际 {names}")
check(assets and assets[0]["size"] == os.path.getsize(apk_path), "资产字节数与本地归档不一致")
digest = assets[0].get("digest") if assets else None
if digest:
    local_sha = hashlib.sha256(open(apk_path, "rb").read()).hexdigest()
    check(digest == f"sha256:{local_sha}", f"资产摘要 {digest} != 本地 sha256:{local_sha}")
sys.exit(0 if ok else 1)
PYEOF
pass "GitHub release 对账通过（仅 1 个 APK 资产，字节一致）"
echo
pass "已发布: https://github.com/$CALW_GITHUB_REPO/releases/tag/$TAG_NAME"
log "release/$APK_NAME  sha256=$APK_SHA"
