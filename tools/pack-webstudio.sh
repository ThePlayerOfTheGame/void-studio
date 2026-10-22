#!/bin/sh
# Pack WebStudio's android branch (a git worktree) into the app's assets.
# usage: tools/pack-webstudio.sh [path to the webstudio checkout, default ~/Projects/webstudio-android]
set -e
src=${1:-$HOME/Projects/webstudio-android}
out=$(dirname "$0")/../studio/src/main/assets/webstudio.tgz
git -C "$src" rev-parse --abbrev-ref HEAD
tar czf "$out" -C "$src" --exclude=.git --exclude=lsp/bin --exclude=places --exclude=__pycache__ .
ls -la "$out"
