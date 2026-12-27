#!/usr/bin/env bash
# Prepares the build: a pinned Suwayomi-Server checkout with the engine module added to its
# Gradle build. Same steps as setup.ps1, for Linux and macOS (and CI). Safe to run again.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
upstream="$here/upstream"
# Suwayomi-Server (MPL-2.0) commit the engine is built and tested against.
commit=4081b05f02456ec099c85127dfa5253e968d48a7

if [ ! -d "$upstream" ]; then
  git clone --filter=blob:none --no-checkout https://github.com/Suwayomi/Suwayomi-Server.git "$upstream"
fi
git -C "$upstream" fetch --depth 1 origin "$commit"
git -C "$upstream" checkout --detach "$commit"

if ! grep -q 'anime-engine' "$upstream/settings.gradle.kts"; then
  cat >> "$upstream/settings.gradle.kts" <<'KTS'

// Added by ProMa-Engines setup.sh
include(":anime-engine")
project(":anime-engine").projectDir = file("../engine")
KTS
fi

# Pin the android-jar Maven repo to the exact commit matching Suwayomi $commit so upstream
# updates to the moving android-jar branch never break reproducible builds.
sed -i.bak 's|Suwayomi-Server/raw/android-jar/|Suwayomi-Server/raw/8d4db0594605e6567a39e4537564d9b5e7e90b7e/|g' "$upstream/build.gradle.kts"
rm -f "$upstream/build.gradle.kts.bak"

# Suwayomi's server module runs the Kotlin compiler out of its default heap.
printf 'org.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g\nkotlin.daemon.jvmargs=-Xmx4g\n' > "$upstream/gradle.properties"
echo "Ready. Build with: (cd upstream && ./gradlew :anime-engine:releaseAssets)"
