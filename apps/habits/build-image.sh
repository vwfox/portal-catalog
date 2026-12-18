#!/bin/sh
# Builds the Habits image from a commit of the habits repository.
#
#   apps/habits/build-image.sh [commit]      default: HEAD of $HABITS_REPO
#
# Environment: HABITS_REPO (default ../habits next to this repository), DDSR_VENDOR (default
# ../ddsr-flow/vendor), IMAGE (default ghcr.io/vwfox/habits:<version from habits.xmi>),
# CONTAINER_ENGINE (podman or docker, default podman), PLATFORM (e.g. linux/arm64 for the Pi;
# default: the build machine's), OVERLAY (paths of the habits working tree laid over the commit, e.g.
# "web package.json" to try changes not yet committed; the image is then marked as such).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
HABITS_REPO=${HABITS_REPO:-$ROOT/../habits}
DDSR_VENDOR=${DDSR_VENDOR:-$ROOT/../ddsr-flow/vendor}
ENGINE=${CONTAINER_ENGINE:-podman}
COMMIT=${1:-HEAD}
VERSION=$(sed -n 's/.*id="habits" version="\([^"]*\)".*/\1/p' "$HERE/habits.xmi")
IMAGE=${IMAGE:-ghcr.io/vwfox/habits:$VERSION}

REVISION=$(git -C "$HABITS_REPO" rev-parse "$COMMIT")
context=$(mktemp -d)
trap 'rm -rf "$context"' EXIT
mkdir -p "$context/habits" "$context/ddsr-flow"
git -C "$HABITS_REPO" archive "$REVISION" | tar -x -C "$context/habits"
if [ -n "${OVERLAY:-}" ]; then
  for path in $OVERLAY; do
    echo "overlay from the working tree: $path"
    tar -C "$HABITS_REPO" --exclude=node_modules --exclude=dist --exclude=dist-portal -cf - "$path" | tar -x -C "$context/habits"
  done
  REVISION="$REVISION+worktree"
fi
cp -r "$DDSR_VENDOR" "$context/ddsr-flow/vendor"

echo "building $IMAGE from habits $REVISION …"
"$ENGINE" build ${PLATFORM:+--platform "$PLATFORM"} --build-arg REVISION="$REVISION" \
  -f "$HERE/Containerfile" -t "$IMAGE" "$context"
echo "built $IMAGE ($("$ENGINE" image inspect --format '{{.Id}}' "$IMAGE"))"
