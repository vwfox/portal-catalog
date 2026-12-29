#!/bin/sh
# Builds the image of ddsr-flow from the workspace of the ddsr-flow repository.
#
#   apps/flow/build-image.sh
#
# Builds all packages there (pnpm -r build; SKIP_BUILD=1 takes what was built last), makes the
# production bundle of @ddsr-flow/server (pnpm deploy --prod, as dev/deploy-pi.sh does) and puts
# it into the image. A workspace with changes not committed marks the image as such (+worktree).
#
# Environment: FLOW_REPO (default ../ddsr-flow next to this repository), IMAGE (default
# ghcr.io/vwfox/ddsr-flow:<version from flow.xmi>), CONTAINER_ENGINE (podman or docker, default
# podman), PLATFORM (default: the build machine's; the bundle holds native modules of this machine,
# so build for the Pi on an arm64 machine).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
FLOW_REPO=$(cd "${FLOW_REPO:-$ROOT/../ddsr-flow}" && pwd)
ENGINE=${CONTAINER_ENGINE:-podman}
VERSION=$(sed -n 's/.*id="flow" version="\([^"]*\)".*/\1/p' "$HERE/flow.xmi")
IMAGE=${IMAGE:-ghcr.io/vwfox/ddsr-flow:$VERSION}
export PATH="$HOME/.local/share/pnpm:$PATH"

REVISION=$(git -C "$FLOW_REPO" rev-parse HEAD)
[ -z "$(git -C "$FLOW_REPO" status --porcelain)" ] || REVISION="$REVISION+worktree"
context=$(mktemp -d)
trap 'rm -rf "$context"' EXIT

if [ "${SKIP_BUILD:-0}" != "1" ]; then
  echo "building the packages of ddsr-flow …"
  (cd "$FLOW_REPO" && pnpm -s -r build)
fi
echo "making the production bundle …"
(cd "$FLOW_REPO" && pnpm --filter @ddsr-flow/server deploy --prod "$context/app" >/dev/null)
rm -rf "$context/app/data" "$context/app/test" "$context/app/src"
[ -f "$context/app/node_modules/@ddsr-flow/editor/dist/index.html" ] || { echo "the editor is not built" >&2; exit 1; }

echo "building $IMAGE from ddsr-flow $REVISION …"
"$ENGINE" build ${PLATFORM:+--platform "$PLATFORM"} --build-arg REVISION="$REVISION" \
  -f "$HERE/Containerfile" -t "$IMAGE" "$context"
echo "built $IMAGE ($("$ENGINE" image inspect --format '{{.Id}}' "$IMAGE"))"
