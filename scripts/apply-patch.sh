#!/usr/bin/env bash
# ============================================================================
# apply-patch.sh —— 把本项目的改造应用到开源底座（交付物 ① 的执行脚本）
# ============================================================================
# 用法：
#   bash apply-patch.sh <底座工程目录>
#
# 它会做什么（每一步都有回显，方便你核对）：
#   1. 校验目标目录确实是那个底座仓库
#   2. 删掉 Firebase / Hilt 相关文件与写死的密钥常量
#   3. 覆盖 Gradle 构建配置为升级后的版本
#   4. 把新增的 com/awilern/chat 源码拷进去
#   5. 替换 AndroidManifest.xml 为改造后的版本
#   6. 输出剩余的「需要你手工确认」清单
#
# 它不会做什么：
#   - 不执行 git 操作（不回滚、不提交）
#   - 不删除你已有的改动，但同名文件会被覆盖（有备份）
# ============================================================================

set -uo pipefail

# ---------------------------------------------------------------------------
# 0. 参数与路径
# ---------------------------------------------------------------------------
TARGET="${1:-}"
PATCH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/patch"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[0;33m'
BLUE='\033[0;34m'; BOLD='\033[1m'; NC='\033[0m'

info()  { printf "${BLUE}[信息]${NC} %s\n" "$*"; }
ok()    { printf "${GREEN}[完成]${NC} %s\n" "$*"; }
warn()  { printf "${YELLOW}[注意]${NC} %s\n" "$*"; }
err()   { printf "${RED}[错误]${NC} %s\n" "$*" >&2; }
step()  { printf "\n${BOLD}==> %s${NC}\n" "$*"; }

if [ -z "$TARGET" ]; then
  err "缺少参数。用法：bash apply-patch.sh <底座工程目录>"
  exit 1
fi

if [ ! -d "$TARGET" ]; then
  err "目录不存在：$TARGET"
  exit 1
fi

TARGET="$(cd "$TARGET" && pwd)"

if [ ! -d "$PATCH_DIR" ]; then
  err "找不到补丁目录：$PATCH_DIR"
  err "请确认本脚本与 patch/ 在同一项目里。"
  exit 1
fi

# ---------------------------------------------------------------------------
# 1. 校验目标
# ---------------------------------------------------------------------------
step "1/6 校验目标工程"

# 底座的标志：app/build.gradle 里含 com.chatgptlite.wanted，或存在 MainActivity
FOUND_BASE=0
if grep -qs "chatgptlite" "$TARGET/app/build.gradle" 2>/dev/null; then
  FOUND_BASE=1
fi
if grep -qs "chatgptlite" "$TARGET/app/build.gradle.kts" 2>/dev/null; then
  FOUND_BASE=1
fi
if [ -d "$TARGET/app/src/main/java/com/chatgptlite" ]; then
  FOUND_BASE=1
fi

if [ "$FOUND_BASE" -eq 0 ]; then
  warn "没在目标里找到 chatgptlite 标志。"
  warn "如果你用的不是 compose-chatgpt-kotlin-android-chatbot，"
  warn "本脚本的「删除 Firebase/Hilt」步骤可能对不上，后面几处需要手工处理。"
  printf "继续吗？[y/N] "
  read -r ans
  case "$ans" in
    y|Y) ;;
    *) info "已取消。"; exit 0 ;;
  esac
else
  ok "已确认是 compose-chatgpt-kotlin-android-chatbot 工程"
fi

# ---------------------------------------------------------------------------
# 2. 备份 + 删除底座里必须去掉的东西
# ---------------------------------------------------------------------------
step "2/6 清理 Firebase / Hilt 并备份被覆盖的文件"

BACKUP="$TARGET/.awilern-backup-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$BACKUP"
info "备份目录：$BACKUP"

# 备份即将被覆盖的文件
for f in \
  "app/build.gradle" "app/build.gradle.kts" \
  "build.gradle" "build.gradle.kts" \
  "settings.gradle" "settings.gradle.kts" \
  "gradle.properties" \
  "gradle/libs.versions.toml" \
  "app/src/main/AndroidManifest.xml" \
  "app/proguard-rules.pro" ; do
  if [ -f "$TARGET/$f" ]; then
    mkdir -p "$BACKUP/$(dirname "$f")"
    cp "$TARGET/$f" "$BACKUP/$f"
  fi
done
ok "已备份 $(find "$BACKUP" -type f | wc -l | tr -d ' ') 个文件"

# 2a. Firebase 配置
if [ -f "$TARGET/app/google-services.json" ]; then
  mv "$TARGET/app/google-services.json" "$BACKUP/"
  ok "已移除 google-services.json（对话不再存第三方云库）"
fi

# 2b. Hilt 生成目录（会和新配置冲突）
rm -rf "$TARGET/app/build/generated/hilt" 2>/dev/null || true

# 2c. 底座里写死 API Key 的常量文件 —— 必须删，否则密钥进 APK
CONST_FILE="$TARGET/app/src/main/java/com/chatgptlite/wanted/constants/Constants.kt"
if [ -f "$CONST_FILE" ]; then
  mkdir -p "$BACKUP/$(dirname "${CONST_FILE#$TARGET/}")"
  cp "$CONST_FILE" "$BACKUP/${CONST_FILE#$TARGET/}"
  warn "发现硬编码常量文件 Constants.kt，已备份到备份目录。"
  warn "本 App 不会引用它；如果你不删，它里面的 openAIApiKey 会留在源码里。"
  warn "建议手工删除该文件（或至少清空 openAIApiKey）。"
fi

# ---------------------------------------------------------------------------
# 3. 覆盖 Gradle 构建配置
# ---------------------------------------------------------------------------
step "3/6 升级构建配置（AGP 8.7.3 / Kotlin 2.1.0 / Compose BOM）"

cp "$PATCH_DIR/gradle/libs.versions.toml" "$TARGET/gradle/libs.versions.toml"
ok "gradle/libs.versions.toml"

# 根 build
if [ -f "$TARGET/build.gradle.kts" ] || [ ! -f "$TARGET/build.gradle" ]; then
  cp "$PATCH_DIR/build.gradle.kts" "$TARGET/build.gradle.kts"
  rm -f "$TARGET/build.gradle"     # Groovy 与 kts 不能共存
  ok "build.gradle.kts（已移除 Groovy 版本）"
else
  cp "$PATCH_DIR/build.gradle.kts" "$TARGET/build.gradle.kts"
  rm -f "$TARGET/build.gradle"
  ok "build.gradle.kts"
fi

cp "$PATCH_DIR/settings.gradle.kts" "$TARGET/settings.gradle.kts"
rm -f "$TARGET/settings.gradle"
ok "settings.gradle.kts"

cp "$PATCH_DIR/gradle.properties" "$TARGET/gradle.properties"
ok "gradle.properties"

# app 模块：原文件可能是 .gradle（Groovy），统一成 .kts
cp "$PATCH_DIR/app/build.gradle.kts.snippet" "$TARGET/app/build.gradle.kts"
rm -f "$TARGET/app/build.gradle"
ok "app/build.gradle.kts"

cp "$PATCH_DIR/app/proguard-rules.pro" "$TARGET/app/proguard-rules.pro"
ok "app/proguard-rules.pro"

if [ -f "$PATCH_DIR/gitignore.txt" ]; then
  # 合并而不是覆盖，避免丢掉你已有的规则
  if [ -f "$TARGET/.gitignore" ]; then
    printf "\n# ---- Awilern 追加 ----\n" >> "$TARGET/.gitignore"
    cat "$PATCH_DIR/gitignore.txt" >> "$TARGET/.gitignore"
    ok ".gitignore（已追加防泄漏规则）"
  else
    cp "$PATCH_DIR/gitignore.txt" "$TARGET/.gitignore"
    ok ".gitignore"
  fi
fi

# Gradle wrapper 版本必须是 8.9+，AGP 8.7.3 才能跑
WRAPPER="$TARGET/gradle/wrapper/gradle-wrapper.properties"
if [ -f "$WRAPPER" ]; then
  sed -i 's#gradle-[0-9.]*-bin\.zip#gradle-8.9-bin.zip#' "$WRAPPER"
  ok "gradle wrapper 已指向 8.9"
else
  warn "没找到 gradle wrapper，请确认 ./gradlew 可用"
fi

# ---------------------------------------------------------------------------
# 4. 拷贝新增源码
# ---------------------------------------------------------------------------
step "4/6 写入新增源码（com/awilern/chat）"

SRC_DST="$TARGET/app/src/main/kotlin"
if [ ! -d "$TARGET/app/src/main/kotlin" ]; then
  # 底座用 java/ 目录放 Kotlin 源码，跟着它的约定走
  SRC_DST="$TARGET/app/src/main/java"
fi
mkdir -p "$SRC_DST"

# 注意 cp -R 的语义：拷目录到已存在的目标下会变成「目标/目录名」。
# 这里显式保证落点是 <src>/com/awilern/chat/，避免多套一层或落错位置。
mkdir -p "$SRC_DST/com/awilern"
cp -R "$PATCH_DIR/app/src/main/kotlin/com/awilern/chat" "$SRC_DST/com/awilern/"
KT_COUNT=$(find "$SRC_DST/com/awilern/chat" -name '*.kt' | wc -l | tr -d ' ')
if [ "$KT_COUNT" -eq 0 ]; then
  err "源码拷贝失败：$SRC_DST/com/awilern/chat 下没有 .kt 文件"
  err "请检查补丁目录：$PATCH_DIR/app/src/main/kotlin/com/awilern/chat"
  exit 1
fi
ok "已拷入 $KT_COUNT 个 Kotlin 文件 → ${SRC_DST#$TARGET/}/com/awilern/chat"

# 测试源码
TEST_DST="$TARGET/app/src/test/kotlin"
if [ ! -d "$TARGET/app/src/test/kotlin" ]; then
  TEST_DST="$TARGET/app/src/test/java"
fi
mkdir -p "$TEST_DST"
if [ -d "$PATCH_DIR/app/src/test/kotlin/com/awilern/chat" ]; then
  mkdir -p "$TEST_DST/com/awilern"
  cp -R "$PATCH_DIR/app/src/test/kotlin/com/awilern/chat" "$TEST_DST/com/awilern/"
  T_COUNT=$(find "$TEST_DST/com/awilern/chat" -name '*.kt' | wc -l | tr -d ' ')
  ok "已拷入 $T_COUNT 个单测文件 → ${TEST_DST#$TARGET/}/com/awilern/chat"
else
  warn "补丁里没有单测目录，跳过"
fi

# 资源
mkdir -p "$TARGET/app/src/main/res/values" "$TARGET/app/src/main/res/xml" "$TARGET/app/src/main/res/drawable"
cp "$PATCH_DIR/app/src/main/res/values/app_config.xml" "$TARGET/app/src/main/res/values/" 2>/dev/null \
  && ok "res/values/app_config.xml（你的配置填写点）"
cp "$PATCH_DIR/app/src/main/res/xml/"*.xml "$TARGET/app/src/main/res/xml/" 2>/dev/null \
  && ok "res/xml/ 网络安全与备份规则"
cp "$PATCH_DIR/app/src/main/res/drawable/"*.xml "$TARGET/app/src/main/res/drawable/" 2>/dev/null \
  && ok "res/drawable/ 资源"

# ---------------------------------------------------------------------------
# 5. 替换 AndroidManifest
# ---------------------------------------------------------------------------
step "5/6 写入 AndroidManifest.xml"

MANIFEST="$TARGET/app/src/main/AndroidManifest.xml"
if [ -f "$MANIFEST" ]; then
  cp "$PATCH_DIR/AndroidManifest.xml" "$MANIFEST"
  ok "AndroidManifest.xml 已替换（含 Scheme / AppLink 回调配置）"
else
  warn "没找到原有 Manifest，直接从补丁写入"
  cp "$PATCH_DIR/AndroidManifest.xml" "$MANIFEST"
  ok "AndroidManifest.xml"
fi

# ---------------------------------------------------------------------------
# 6. 收尾提示
# ---------------------------------------------------------------------------
step "6/6 还需要你手工处理的"

cat <<'EOF'
以下内容脚本无法自动判断，需要你看一眼：

  ① 底座剩余的旧界面文件
     目录 app/src/main/java/com/chatgptlite/wanted/ 下还有一堆旧页面
     （Conversation.kt、AppDrawer.kt、MessageCard.kt 等）。
     它们不再被导航引用，但仍在编译，如果报错可以整个删掉：

       rm -rf app/src/main/java/com/chatgptlite

     ⚠️ 删之前确认 app/src/main/java/com/awilern 已在位（本脚本已拷入）。

  ② 应用名与图标
     res/values/strings.xml 里把 app_name 改成 Awilern。
     图标替换 res/mipmap-* 下的文件即可。

  ③ 你的四项配置
     打开 res/values/app_config.xml 填写：
       - QQ 群号 / TG 链接
       - 打赏收款码（放 res/drawable/donate_qr.png）
       - DSH 登录端点（不填则用自带中转页）

  ④ 首次同步
     ./gradlew assembleDebug
     第一次会下载约 1-2 GB 依赖，慢是正常的。

祝顺利。有问题看 docs/05-运行打包.md 的排错章节。
EOF

printf "\n"
ok "补丁应用完毕。备份在：$BACKUP"
info "下一步：cd $TARGET && ./gradlew assembleDebug"
