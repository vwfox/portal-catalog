#!/bin/sh
# Builds the launcher's image from a commit of the pi-start repository.
#
#   apps/launcher/build-image.sh [commit]      default: HEAD of $PI_START_REPO
#
# Environment: PI_START_REPO (default ../pi-start next to this repository), IMAGE (default
# ghcr.io/vwfox/pi-start:<version from launcher.xmi>), CONTAINER_ENGINE (podman or docker, default
# podman), PLATFORM (e.g. linux/arm64 for the Pi; default: the build machine's), OVERLAY (paths of
# the working tree laid over the commit, e.g. "html portal" to take changes not yet committed; the
# image is then marked as such).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
PI_START_REPO=${PI_START_REPO:-$ROOT/../pi-start}
ENGINE=${CONTAINER_ENGINE:-podman}
COMMIT=${1:-HEAD}
VERSION=$(sed -n 's/.*id="launcher" version="\([^"]*\)".*/\1/p' "$HERE/launcher.xmi")
IMAGE=${IMAGE:-ghcr.io/vwfox/pi-start:$VERSION}

REVISION=$(git -C "$PI_START_REPO" rev-parse "$COMMIT")
context=$(mktemp -d)
trap 'rm -rf "$context"' EXIT
mkdir -p "$context/pi-start"
git -C "$PI_START_REPO" archive "$REVISION" | tar -x -C "$context/pi-start"
if [ -n "${OVERLAY:-}" ]; then
  for path in $OVERLAY; do
    echo "overlay from the working tree: $path"
    tar -C "$PI_START_REPO" --exclude=node_modules --exclude=dist-portal -cf - "$path" | tar -x -C "$context/pi-start"
  done
  REVISION="$REVISION+worktree"
fi

echo "building $IMAGE from pi-start $REVISION …"
"$ENGINE" build ${PLATFORM:+--platform "$PLATFORM"} --build-arg REVISION="$REVISION" \
  -f "$HERE/Containerfile" -t "$IMAGE" "$context"
echo "built $IMAGE ($("$ENGINE" image inspect --format '{{.Id}}' "$IMAGE"))"
