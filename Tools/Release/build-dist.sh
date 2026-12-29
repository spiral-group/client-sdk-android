#!/usr/bin/env bash
# Copyright 2026 the Spiral authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Builds Spiral's livekit-android release, the version gradle.properties names, into build/dist/v<version>/: the files of
# a GitHub release of spiral-group/client-sdk-android (tag v<version>), in the Ivy layout the app reads
# (v[revision]/[artifact]-[revision](-[classifier])(.[ext])), with Gradle module metadata and a .sha256 per file. Every
# Android checkout of Spiral reads ../client-sdk-android/build/dist (its settings.gradle.kts) and pins the sha256 of the
# AAR, the module, the POM and the sources jar. Local only: it pushes and uploads nothing, and signs nothing.
#
#   Tools/Release/build-dist.sh [--replace] [--allow-dirty]
#
# A version that build/dist has already is refused, unless --replace. A working copy with changes is refused, unless
# --allow-dirty (PROVENANCE.json then says "-dirty"). Other versions in build/dist stay.

set -euo pipefail

fail() { echo "error: $*" >&2; exit 1; }

replace=no
allow_dirty=no
for arg in "$@"; do
    case "$arg" in
        --replace) replace=yes ;;
        --allow-dirty) allow_dirty=yes ;;
        *) fail "usage: $0 [--replace] [--allow-dirty]" ;;
    esac
done

root=$(cd "$(dirname "$0")/../.." && pwd -P)
cd "$root"
version=$(sed -n 's/^VERSION_NAME=//p' gradle.properties)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+-spiral\.[0-9]+$ ]] || fail "VERSION_NAME $version is not <upstream>-spiral.<n>"
artifact=livekit-android
dist=$root/build/dist
target=$dist/v$version
[ ! -e "$target" ] || [ "$replace" = yes ] || fail "$target exists; bump VERSION_NAME, or pass --replace"
commit=$(git rev-parse HEAD)
if [ -n "$(git status --porcelain)" ]; then
    [ "$allow_dirty" = yes ] || fail "the working copy has changes: commit them, or pass --allow-dirty"
    commit=$commit-dirty
fi
branch=$(git symbolic-ref --short -q HEAD) || fail "on no branch; PROVENANCE.json names one"
[[ $branch == spiral/* ]] || fail "$branch is not a spiral/* branch"
upstream=$(git describe --tags --abbrev=0 --match 'v[0-9]*' --exclude '*-spiral.*' HEAD)
[ "$upstream" = "v${version%-spiral.*}" ] || fail "VERSION_NAME $version doesn't sit on its upstream tag ($upstream)"

stage=$root/build/release-stage
rm -rf "$stage"
# Maven Local, moved into the stage: the build's other repositories are Sonatype's, which nothing here may reach.
./gradlew --console=plain :livekit-android-sdk:publishReleasePublicationToMavenLocal \
    -PRELEASE_SIGNING_ENABLED=false "-Dmaven.repo.local=$stage/repo"
published=$stage/repo/io/livekit/$artifact/$version

mkdir -p "$dist"
partial=$dist/.v$version.partial
old=$dist/.v$version.old
rm -rf "$partial" "$old"
mkdir "$partial"
for suffix in .aar .module .pom -sources.jar -javadoc.jar; do
    file=$artifact-$version$suffix
    [ -f "$published/$file" ] || fail "the build made no $file"
    cp -p "$published/$file" "$partial/$file"
    (cd "$partial" && shasum -a 256 "$file" | cut -d' ' -f1 > "$file.sha256")
done
grep -q "\"url\": \"$artifact-$version.aar\"" "$partial/$artifact-$version.module" || fail "the module names another AAR"
cat > "$partial/PROVENANCE.json" <<JSON
{
  "artifact": "io.livekit:$artifact:$version",
  "commit": "$commit",
  "branch": "$branch",
  "upstreamTag": "$upstream",
  "gradle": "$(sed -n 's/.*gradle-\(.*\)-bin.zip/\1/p' gradle/wrapper/gradle-wrapper.properties)",
  "java": "$("${JAVA_HOME:+$JAVA_HOME/bin/}java" -version 2>&1 | head -1 | sed 's/"/\\"/g')"
}
JSON
if [ -e "$target" ]; then mv "$target" "$old"; fi
mv "$partial" "$target"
rm -rf "$old" "$stage"
echo "Added $target; build/dist now has: $(cd "$dist" && ls -d v* | tr '\n' ' ')"
cat "$target"/*.sha256 | paste -d' ' - <(cd "$target" && ls ./*.sha256 | sed 's|^\./||; s|\.sha256$||')
