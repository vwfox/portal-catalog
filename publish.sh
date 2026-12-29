#!/bin/sh
# Publishes the catalogue: pushes the images of its packages to their registry, builds the
# catalogue for its public address (images pinned to the registry's digest), verifies it and puts
# dist/ on the branch gh-pages, which GitHub Pages serves.
#
#   ./publish.sh                 everything
#   ./publish.sh --no-images     the images are in the registry already
#   ./publish.sh --dry-run       build and verify only, push nothing
#
# Environment:
#   CATALOG_URL        public address of dist/catalog/ (default: GitHub Pages of the remote origin,
#                      https://<owner>.github.io/<repo>/catalog/)
#   CONTAINER_ENGINE   podman (default) or docker
#   PAGES_BRANCH       default gh-pages
#
# The build runs in a copy of this repository, so that dist/ here — what a portal on this machine
# takes, pinned to local image ids (build --local-images) — stays as it is. The private keys are
# read from keys/ here and never copied into what is published: only dist/ goes to the branch.
#
# Before the first run: `podman login ghcr.io` with a token that may write packages
# (gh auth refresh -s write:packages; gh auth token | podman login ghcr.io -u <user> --password-stdin),
# and after it, once: make the packages public on GitHub (Packages → the package → Package
# settings → Change visibility), and set Pages to the branch gh-pages (Settings → Pages).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE"
ENGINE=${CONTAINER_ENGINE:-podman}
PAGES_BRANCH=${PAGES_BRANCH:-gh-pages}
IMAGES=yes
DRY=no
for arg in "$@"; do
  case "$arg" in
    --no-images) IMAGES=no ;;
    --dry-run) DRY=yes ;;
    *) echo "unknown option: $arg" >&2; exit 2 ;;
  esac
done

[ -f keys/publisher.key ] && [ -f keys/source.key ] || { echo "keys/publisher.key and keys/source.key are needed" >&2; exit 1; }

if [ -z "${CATALOG_URL:-}" ]; then
  origin=$(git remote get-url origin 2>/dev/null || true)
  slug=$(printf '%s' "$origin" | sed -n 's#.*github\.com[:/]\([^/]*\)/\([^/.]*\)\(\.git\)\{0,1\}$#\1/\2#p')
  [ -n "$slug" ] || { echo "no GitHub remote origin: set CATALOG_URL" >&2; exit 1; }
  CATALOG_URL="https://${slug%%/*}.github.io/${slug#*/}/catalog/"
fi
case "$CATALOG_URL" in https://*/) ;; *) echo "CATALOG_URL has to be https://…/ (with the slash at the end)" >&2; exit 1 ;; esac
echo "catalogue at $CATALOG_URL"

# the images the packages name, image="image:REPOSITORY:TAG"
images=$(sed -n 's/.*image="image:\([^"@]*:[^"@]*\)".*/\1/p' apps/*/*.xmi | sort -u)
if [ "$IMAGES" = yes ]; then
  for image in $images; do
    if [ "$DRY" = yes ]; then
      echo "would push $image"
    else
      echo "pushing $image"
      if [ "$ENGINE" = podman ] && podman manifest exists "$image" 2>/dev/null; then
        # a multi-arch image: the index and the images of all its platforms
        podman manifest push -q --all "$image" "docker://$image"
      else
        "$ENGINE" push -q "$image"
      fi
    fi
  done
fi

base=$(mktemp -d)
work="$base/catalog"
trap 'rm -rf "$base"' EXIT
mkdir "$work"
git ls-files -z | tar --null -T - -cf - | tar -x -C "$work"
# what the packages take from next to this repository (../habits/dist-portal/…, ../pi-start/…)
for neighbour in "$(dirname "$HERE")"/*; do
  [ "$neighbour" = "$HERE" ] || ln -s "$neighbour" "$base/"
done
# the keys stay here: the copy only links to them, and dist/ never contains them
ln -s "$HERE/keys" "$work/keys"
(cd "$work" && CATALOG_URL="$CATALOG_URL" java tools/Catalog.java build && java tools/Catalog.java verify)

if find "$work/dist" -name '*.key' | grep -q .; then
  echo "a key in dist/ — not published" >&2
  exit 1
fi

if [ "$DRY" = yes ]; then
  echo "dry run: built and verified in $work/dist, nothing pushed"
  exit 0
fi

# dist/ as the only content of the branch, one commit per publication
pages=$(mktemp -d)
trap 'rm -rf "$base" "$pages"; git worktree prune' EXIT
git worktree add -q --detach "$pages"
(
  cd "$pages"
  if git rev-parse -q --verify "refs/remotes/origin/$PAGES_BRANCH" >/dev/null || git fetch -q origin "$PAGES_BRANCH" 2>/dev/null; then
    git checkout -q -B "$PAGES_BRANCH" "origin/$PAGES_BRANCH"
  else
    git checkout -q --orphan "$PAGES_BRANCH"
  fi
  git rm -rqf --ignore-unmatch . >/dev/null
  cp -R "$work/dist/." .
  touch .nojekyll
  git add -A
  sequence=$(sed -n 's/.*sequence="\([0-9]*\)".*/\1/p' catalog/index.xmi | head -1)
  git commit -q -m "Catalogue, sequence $sequence" && git push -q origin "$PAGES_BRANCH"
  echo "published sequence $sequence on $PAGES_BRANCH"
)
git worktree remove --force "$pages"
echo "to subscribe: ${CATALOG_URL%catalog/}source.xmi, the publisher: ${CATALOG_URL%catalog/}trust/publisher.xmi"
