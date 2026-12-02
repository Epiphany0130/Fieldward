#!/bin/zsh
set -eu
cd "${0:A:h}"
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
base=http://127.0.0.1:5180
if curl --fail --silent --max-time 3 "$base/api/health" >/dev/null; then
  open "$base"
  exit 0
fi
mkdir -p .fieldward-runtime
chmod 700 .fieldward-runtime
echo '正在启动 Fieldward。若数据库隧道需要重新登录，SSH 会在此窗口提示。'
exec python3 scripts/start-desktop.py --connect-db --open-browser
