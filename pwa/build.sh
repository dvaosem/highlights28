#!/usr/bin/env bash
# Zloží PWA do dist-pwa/ (statický hosting, napr. dvaosem.com/h28/). Použitie: pwa/build.sh [verzia]
set -euo pipefail
cd "$(dirname "$0")"
VER="${1:-dev}"
[ -d node_modules/@ffmpeg/core ] || npm ci --no-audit --no-fund
OUT=../dist-pwa; rm -rf "$OUT"; mkdir -p "$OUT/ff"
cp ../app/src/main/assets/index.html "$OUT/index.html"
cp web.js manifest.webmanifest "$OUT/"
cp icons/*.png "$OUT/"
sed "s/__VER__/$VER/" sw.js > "$OUT/sw.js"
cp node_modules/@ffmpeg/ffmpeg/dist/umd/ffmpeg.js node_modules/@ffmpeg/ffmpeg/dist/umd/814.ffmpeg.js "$OUT/ff/"
cp node_modules/@ffmpeg/core/dist/umd/ffmpeg-core.js node_modules/@ffmpeg/core/dist/umd/ffmpeg-core.wasm "$OUT/ff/"
python3 - "$OUT/index.html" <<'PY'
import sys
p=sys.argv[1];s=open(p).read()
tags='<link rel="manifest" href="manifest.webmanifest"><link rel="apple-touch-icon" href="icon-180.png"><meta name="apple-mobile-web-app-capable" content="yes"><meta name="mobile-web-app-capable" content="yes"><meta name="apple-mobile-web-app-status-bar-style" content="black-translucent"><meta name="apple-mobile-web-app-title" content="hl28"><script src="web.js"></script>'
assert '</head>' in s
s=s.replace('</head>',tags+'</head>',1)
open(p,'w').write(s)
PY
echo "PWA hotová: $OUT (verzia $VER)"
