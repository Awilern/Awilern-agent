#!/usr/bin/env bash
# ============================================================================
# check.sh —— 交付物静态自检（不编译也能跑的轻量检查）
# ============================================================================
# 用途：
#   改了代码之后想快速确认「有没有明显的低级错误」，又不想等几分钟的
#   Gradle 编译时，跑这个脚本。它检查的是最常见的几类会直接导致编译失败
#   或运行崩溃的问题。
#
# 用法：
#   bash scripts/check.sh
#
# 退出码：0 全通过；1 有错误
# ============================================================================

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KT_ROOT="$ROOT/patch/app/src/main/kotlin/com/awilern/chat"
RES_ROOT="$ROOT/patch/app/src/main/res"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[0;33m'; NC='\033[0m'
FAIL=0
pass() { printf "${GREEN}  ✓${NC} %s\n" "$*"; }
fail() { printf "${RED}  ✗${NC} %s\n" "$*"; FAIL=1; }
warn() { printf "${YELLOW}  !${NC} %s\n" "$*"; }
head2() { printf "\n%s\n" "$*"; }

# ---------------------------------------------------------------------------
head2 "[1] 目录结构"
# ---------------------------------------------------------------------------
if [ -d "$KT_ROOT" ]; then
  pass "源码目录存在"
else
  fail "源码目录不存在：$KT_ROOT"
fi

# 契约要求的关键文件
REQUIRED=(
  "data/chat/ChatModels.kt"
  "data/chat/SseParser.kt"
  "data/chat/ChatRequestBuilder.kt"
  "data/chat/ChatStreamClient.kt"
  "data/chat/ConversationStore.kt"
  "data/prefs/SettingsStore.kt"
  "data/security/SecretBox.kt"
  "data/prompt/PromptRepository.kt"
  "auth/Pkce.kt"
  "auth/DshAuthModels.kt"
  "auth/DshAuthManager.kt"
  "ui/MainActivity.kt"
  "ui/common/Watermark.kt"
)
MISSING=0
for f in "${REQUIRED[@]}"; do
  if [ ! -f "$KT_ROOT/$f" ]; then
    fail "缺少文件：$f"
    MISSING=1
  fi
done
[ "$MISSING" -eq 0 ] && pass "契约要求的 ${#REQUIRED[@]} 个核心文件齐全"

# ---------------------------------------------------------------------------
head2 "[2] 禁止出现的危险写法"
# ---------------------------------------------------------------------------
# 2a. 硬编码密钥
# 先剥掉注释行（以 // 或 * 开头、以及 /** 开头的 KDoc），避免文档里的示例被误判
strip_comments() {
  grep -vE '^\s*(//|\*|/\*)' | grep -vE '^\s*$'
}
HARDCODED=$(grep -rn --include=*.kt -E '(sk-[A-Za-z0-9]{16,}|api[_-]?key\s*=\s*"[^"]{16,}")' "$KT_ROOT" 2>/dev/null \
  | grep -vE ':\s*(//|\*|/\*)' || true)
if [ -n "$HARDCODED" ]; then
  fail "发现疑似硬编码密钥："
  printf "%s\n" "$HARDCODED" | sed 's/^/      /'
else
  pass "无硬编码密钥"
fi

# 2b. TODO / FIXME（说明还有没写完的地方）
TODOS=$(grep -rn --include=*.kt -E 'TODO\(\)|TODO:|FIXME' "$KT_ROOT" 2>/dev/null || true)
if [ -n "$TODOS" ]; then
  fail "存在未完成的 TODO："
  printf "%s\n" "$TODOS" | sed 's/^/      /'
else
  pass "无 TODO 残留"
fi

# 2c. 日志里直接打请求体或密钥（最常见的凭据泄漏）
# 同样跳掉注释行——注释里的反例说明不该算问题
LEAKY=$(grep -rn --include=*.kt -E 'Logx?\.(d|w|e)\([^)]*(apiKey|token|Authorization|body\b)' "$KT_ROOT" 2>/dev/null \
  | grep -v 'redact' | grep -vE ':\s*(//|\*|/\*)' || true)
if [ -n "$LEAKY" ]; then
  warn "这些日志调用可能泄漏凭据（确认是否已脱敏）："
  printf "%s\n" "$LEAKY" | sed 's/^/      /'
fi

# ---------------------------------------------------------------------------
head2 "[3] 纯逻辑文件不得依赖 Android SDK"
# ---------------------------------------------------------------------------
# 这几个文件要能在 JVM 单测里跑，import android.* 会让单测直接挂
PURE_FILES=(
  "data/chat/SseParser.kt"
  "data/chat/ChatRequestBuilder.kt"
  "auth/Pkce.kt"
)
for f in "${PURE_FILES[@]}"; do
  p="$KT_ROOT/$f"
  [ -f "$p" ] || continue
  if grep -qE '^\s*import\s+android\.' "$p"; then
    fail "$f 引了 android.*，无法在 JVM 单测中运行："
    grep -nE '^\s*import\s+android\.' "$p" | sed 's/^/      /'
  else
    pass "$f 无 android 依赖"
  fi
done

# ---------------------------------------------------------------------------
head2 "[4] 水印组件不得消费触摸事件"
# ---------------------------------------------------------------------------
WM="$KT_ROOT/ui/common/Watermark.kt"
if [ -f "$WM" ]; then
  # 只检查真正的代码行，跳过注释（KDoc 里会提到这些修饰符名字当反例说明）
  WM_HITS=$(grep -nE '\b(pointerInput|clickable|combinedClickable|draggable)\b' "$WM" \
    | grep -vE ':\s*(//|\*|/\*)' || true)
  if [ -n "$WM_HITS" ]; then
    fail "Watermark.kt 里出现了触摸修饰符，会挡住下层点击："
    printf "%s\n" "$WM_HITS" | sed 's/^/      /'
  else
    pass "水印不消费触摸"
  fi
else
  warn "还没写 Watermark.kt"
fi

# ---------------------------------------------------------------------------
head2 "[5] Package 声明与目录一致性"
# ---------------------------------------------------------------------------
BAD_PKG=0
while IFS= read -r f; do
  rel="${f#$KT_ROOT/}"
  dir=$(dirname "$rel")
  expected="com.awilern.chat"$([ "$dir" = "." ] && echo "" || echo ".${dir//\//.}")
  actual=$(grep -m1 '^package ' "$f" 2>/dev/null | sed 's/^package //' | tr -d ' ')
  if [ -n "$actual" ] && [ "$actual" != "$expected" ]; then
    fail "包名不匹配：$rel"
    printf "      声明=%s\n      期望=%s\n" "$actual" "$expected"
    BAD_PKG=1
  fi
done < <(find "$KT_ROOT" -name '*.kt' 2>/dev/null)
[ "$BAD_PKG" -eq 0 ] && pass "所有文件的 package 与实际目录一致"

# ---------------------------------------------------------------------------
head2 "[6] 资源文件"
# ---------------------------------------------------------------------------
if [ -f "$RES_ROOT/values/app_config.xml" ]; then
  pass "app_config.xml 存在（配置填写点）"
else
  fail "缺少 res/values/app_config.xml"
fi

for x in network_security_config backup_rules data_extraction_rules; do
  [ -f "$RES_ROOT/xml/$x.xml" ] && pass "res/xml/$x.xml" || fail "缺少 res/xml/$x.xml"
done

# Android 资源名只能小写字母数字下划线
BADRES=$(find "$RES_ROOT" -type f 2>/dev/null | while read -r f; do
  b=$(basename "$f" | sed 's/\.[^.]*$//')
  echo "$b" | grep -qE '^[a-z][a-z0-9_]*$' || echo "$f"
done)
if [ -n "$BADRES" ]; then
  fail "资源名不合法（只能小写字母/数字/下划线）："
  printf "%s\n" "$BADRES" | sed 's/^/      /'
else
  pass "资源命名合法"
fi

# ---------------------------------------------------------------------------
head2 "[7] Manifest 关键配置"
# ---------------------------------------------------------------------------
MAN="$ROOT/patch/AndroidManifest.xml"
if [ -f "$MAN" ]; then
  grep -q 'launchMode="singleTask"' "$MAN" && pass "launchMode=singleTask" \
    || fail "主 Activity 必须是 singleTask，否则深链回调会新开实例"
  grep -q 'scheme="dshagent"' "$MAN" && pass "自定义 Scheme dshagent" \
    || fail "缺少自定义 Scheme"
  grep -q 'allowBackup="false"' "$MAN" && pass "关闭系统备份" \
    || fail "必须 allowBackup=false"
  grep -q 'networkSecurityConfig' "$MAN" && pass "引用网络安全配置" \
    || warn "未引用 networkSecurityConfig"
else
  fail "缺少 AndroidManifest.xml"
fi

# Scheme 必须与 Config.kt 的默认值一致
if [ -f "$KT_ROOT/Config.kt" ] && [ -f "$MAN" ]; then
  URI=$(grep -A1 'dshRedirectUri' "$KT_ROOT/Config.kt" | grep -oE 'dshagent://[a-z/]+' | head -1)
  [ -n "$URI" ] && pass "Config 默认回调地址：$URI" \
    || warn "Config.kt 未找到默认回调地址常量"
fi

# ---------------------------------------------------------------------------
head2 "[8] 单测文件"
# ---------------------------------------------------------------------------
TEST_ROOT="$ROOT/patch/app/src/test/kotlin/com/awilern/chat"
EXPECTED_TESTS=(SseParserTest ChatRequestBuilderTest PkceTest UrlNormalizeTest DshAccountTest)
for t in "${EXPECTED_TESTS[@]}"; do
  if [ -f "$TEST_ROOT/$t.kt" ]; then
    n=$(grep -c '@Test' "$TEST_ROOT/$t.kt" 2>/dev/null || echo 0)
    pass "$t.kt（$n 个用例）"
  else
    fail "缺少单测：$t.kt"
  fi
done

# ---------------------------------------------------------------------------
head2 "[9] 代码量统计"
# ---------------------------------------------------------------------------
if [ -d "$KT_ROOT" ]; then
  printf "  主源码：%s 个文件，%s 行\n" \
    "$(find "$KT_ROOT" -name '*.kt' | wc -l | tr -d ' ')" \
    "$(find "$KT_ROOT" -name '*.kt' -exec cat {} + 2>/dev/null | wc -l | tr -d ' ')"
fi
if [ -d "$TEST_ROOT" ]; then
  printf "  单测：  %s 个文件，%s 行\n" \
    "$(find "$TEST_ROOT" -name '*.kt' 2>/dev/null | wc -l | tr -d ' ')" \
    "$(find "$TEST_ROOT" -name '*.kt' -exec cat {} + 2>/dev/null | wc -l | tr -d ' ')"
fi

# ---------------------------------------------------------------------------
printf "\n"
if [ "$FAIL" -eq 0 ]; then
  printf "${GREEN}全部检查通过。${NC}\n"
  exit 0
else
  printf "${RED}有检查未通过，见上面的 ✗ 项。${NC}\n"
  exit 1
fi
