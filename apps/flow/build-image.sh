#!/bin/sh
# Builds the image of ddsr-flow from the workspace of the ddsr-flow repository.
#
#   apps/flow/build-image.sh
#
# Builds all packages there (pnpm -r build; SKIP_BUILD=1 takes what was built last), makes the
# production bundle of @ddsr-flow/server (pnpm deploy --prod, as dev/deploy-pi.sh does) and puts
# it into the image. A workspace with changes not committed marks the image as such (+worktree).
#
# The image is one for several platforms (a manifest list, pushed as an OCI index by publish.sh):
# the bundle is JavaScript only, the same for all of them. Its one native module, @node-rs/bcrypt
# of Node-RED, is there for this machine only; elsewhere Node-RED takes bcryptjs, and the flow
# server needs neither (Node-RED's admin is off). Only the RUN of the Containerfile runs under
# emulation (qemu-user-static, binfmt) for a foreign platform.
#
# Environment: FLOW_REPO (default ../ddsr-flow next to this repository), IMAGE (default
# ghcr.io/vwfox/ddsr-flow:<version from flow.xmi>), PLATFORMS (default linux/amd64,linux/arm64;
# the Raspberry Pi with a 64-bit system is linux/arm64). Needs podman.
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
FLOW_REPO=$(cd "${FLOW_REPO:-$ROOT/../ddsr-flow}" && pwd)
PLATFORMS=${PLATFORMS:-linux/amd64,linux/arm64}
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

echo "building $IMAGE for $PLATFORMS from ddsr-flow $REVISION …"
# a manifest list of the same name from an earlier build would get the new images added to the old
podman manifest rm "$IMAGE" >/dev/null 2>&1 || podman rmi "$IMAGE" >/dev/null 2>&1 || true
podman build --platform "$PLATFORMS" --manifest "$IMAGE" --build-arg REVISION="$REVISION" \
  -f "$HERE/Containerfile" "$context"
podman manifest inspect "$IMAGE" | sed -n 's/.*"architecture": *"\([^"]*\)".*/  built for \1/p'
