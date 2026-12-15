#!/usr/bin/env bash
# Prints the GitHub release notes for a tag: its section of CHANGELOG.md, then how to install.
#   scripts/release-notes.sh v0.1.0
# Fails when CHANGELOG.md has no "## v0.1.0" section, so a release never goes out without notes.
set -euo pipefail

[[ $# -eq 1 ]] || { echo "usage: scripts/release-notes.sh TAG" >&2; exit 2; }
tag="$1"
root="$(cd "$(dirname "$0")/.." && pwd)"

# The section body: from the line after "## TAG" (optionally followed by " - date") to the next "## ".
notes="$(awk -v tag="$tag" '
    /^## / { if (found) exit; found = ($2 == tag) ; next }
    found { print }
' "$root/CHANGELOG.md")"
[[ -n "${notes//[$'\n' ]/}" ]] || { echo "CHANGELOG.md has no notes under \"## $tag\"" >&2; exit 1; }

base="https://github.com/zechuan-start/adbx/releases/download/$tag"
printf '%s\n' "$notes"
cat <<EOF

## 安装

下载对应平台的包, 解压得到一个 \`adbx\` 文件, 放进 PATH 里的目录. 不用装 JDK, Android SDK 或 Go.

| 系统 | 文件 |
|---|---|
| macOS (Apple 芯片) | [adbx-darwin-arm64.tar.gz]($base/adbx-darwin-arm64.tar.gz) |
| macOS (Intel) | [adbx-darwin-amd64.tar.gz]($base/adbx-darwin-amd64.tar.gz) |
| Linux x86_64 | [adbx-linux-amd64.tar.gz]($base/adbx-linux-amd64.tar.gz) |
| Linux arm64 | [adbx-linux-arm64.tar.gz]($base/adbx-linux-arm64.tar.gz) |
| Windows x86_64 | [adbx-windows-amd64.zip]($base/adbx-windows-amd64.zip) |

\`\`\`
curl -LO $base/adbx-darwin-arm64.tar.gz -LO $base/checksums.txt
shasum -a 256 -c checksums.txt --ignore-missing
tar -xzf adbx-darwin-arm64.tar.gz
\`\`\`

Homebrew (macOS, Linux; 装的是最新版):

\`\`\`
brew tap zechuan-start/adbx https://github.com/zechuan-start/adbx
brew install zechuan-start/adbx/adbx
\`\`\`

使用前提: 电脑上有 adb (\`brew install --cask android-platform-tools\` 或 Android SDK Platform-Tools), 手机是 Android 14 及以上并打开了 USB 调试. 先跑 \`adbx doctor\` 逐项检查. 给 AI agent 的使用说明在仓库的 [skills/adbx/SKILL.md](https://github.com/zechuan-start/adbx/blob/main/skills/adbx/SKILL.md).
EOF
