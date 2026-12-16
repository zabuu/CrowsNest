#!/usr/bin/env bash
# Build a signed release APK and publish it as a GitHub release.
# Installed copies of the app pick it up on their next launch (see app/.../update/AppUpdater.kt).
#
# Usage:   scripts/release.sh <version> ["release notes"]
# Example: scripts/release.sh 1.0.1 "Fix remote focus on the home screen"
#
# Needs: a clean git tree, the `gh` CLI signed in, and the signing properties
# (keystore.file, keystore.password, signing.key.alias, signing.key.password)
# in ~/.gradle/gradle.properties or $GRADLE_USER_HOME/gradle.properties.
# Optional env: UPDATE_REPO (default zabuu/CrowsNest), JAVA_HOME (JDK 17+).
set -euo pipefail

VERSION="${1:?usage: scripts/release.sh <version> [notes]}"
VERSION="${VERSION#v}"
NOTES="${2:-Crow’s Nest $VERSION}"
REPO="${UPDATE_REPO:-zabuu/CrowsNest}"
TAG="v$VERSION"

cd "$(dirname "$0")/.."

[[ "$VERSION" =~ ^[0-9]{1,2}\.[0-9]{1,2}\.[0-9]{1,2}$ ]] || { echo "Version must look like 1.2.3" >&2; exit 1; }
[[ -z "$(git status --porcelain)" ]] || { echo "Working tree is not clean; commit first." >&2; exit 1; }
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null && { echo "Tag $TAG already exists." >&2; exit 1; }

./gradlew assembleLibreRelease -Pjellyfin.version="$VERSION" -Pcrowsnest.update.repo="$REPO" --console=plain -q

APK=$(ls app/build/outputs/apk/libre/release/*.apk | head -1)
OUT="app/build/outputs/CrowsNest-$VERSION.apk"
cp "$APK" "$OUT"
echo "Built $OUT"

git tag -a "$TAG" -m "Crow’s Nest $VERSION"
git push origin HEAD "$TAG"
gh release create "$TAG" "$OUT" --repo "$REPO" --title "Crow’s Nest $VERSION" --notes "$NOTES"
echo "Published $TAG. TVs will offer the update on their next launch."
