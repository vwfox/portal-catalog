#!/bin/sh
# Builds the launcher's image from a commit of the pi-start repository.
#
#   apps/launcher/build-image.sh [commit]      default: HEAD of $PI_START_REPO
#
# Environment: PI_START_REPO (default ../pi-start next to this repository), IMAGE (default
# the image launcher.xmi names), CONTAINER_ENGINE (podman or docker, default
# podman), PLATFORMS (default linux/amd64,linux/arm64: one image for PCs and the Pi, as a manifest
# list; with docker or a single platform a plain image), OVERLAY (paths of
# the working tree laid over the commit, e.g. "html portal" to take changes not yet committed; the
# image is then marked as such).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
PI_START_REPO=${PI_START_REPO:-$ROOT/../pi-start}
ENGINE=${CONTAINER_ENGINE:-podman}
COMMIT=${1:-HEAD}
# the image the package names: a package version may keep the image of the one before
IMAGE=${IMAGE:-$(sed -n 's/.*image="image:\([^"]*\)".*/\1/p' "$HERE/launcher.xmi")}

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

# the launcher on a page of its own, built here once: plain JavaScript for every platform (a stage of
# its own in the Containerfile let podman take one platform's layers for the other's)
echo "building the page of its own …"
(cd "$context/pi-start/portal" && npm ci --no-audit --no-fund --silent && npx vite build -c vite.page.config.ts --logLevel warn && rm -rf node_modules)
[ -f "$context/pi-start/dist-portal/page/launcher.js" ] || { echo "the page was not built" >&2; exit 1; }

PLATFORMS=${PLATFORMS:-${PLATFORM:-linux/amd64,linux/arm64}}
echo "building $IMAGE for $PLATFORMS from pi-start $REVISION …"
if [ "$ENGINE" = podman ]; then
  # a manifest list of that name from before would take the new images beside the old ones
  podman manifest rm "$IMAGE" >/dev/null 2>&1 || podman rmi "$IMAGE" >/dev/null 2>&1 || true
  podman build --platform "$PLATFORMS" --manifest "$IMAGE" --build-arg REVISION="$REVISION" \
    -f "$HERE/Containerfile" "$context"
  podman manifest inspect "$IMAGE" | sed -n 's/.*"architecture": "\([^"]*\)".*/built for \1/p'
else
  "$ENGINE" build --platform "$PLATFORMS" --build-arg REVISION="$REVISION" \
    -f "$HERE/Containerfile" -t "$IMAGE" "$context"
  echo "built $IMAGE ($("$ENGINE" image inspect --format '{{.Id}}' "$IMAGE"))"
fi
