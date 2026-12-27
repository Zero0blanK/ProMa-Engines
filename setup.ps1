# Prepares the build: a pinned Suwayomi-Server checkout with the engine module added to its
# Gradle build. Run from anywhere; safe to run again. (setup.sh does the same on Linux/macOS.)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$upstream = Join-Path $here 'upstream'
# Suwayomi-Server (MPL-2.0) commit the spike is built and tested against.
$commit = '4081b05f02456ec099c85127dfa5253e968d48a7'

if (-not (Test-Path $upstream)) {
  git clone --filter=blob:none --no-checkout https://github.com/Suwayomi/Suwayomi-Server.git $upstream
}
git -C $upstream fetch --depth 1 origin $commit
git -C $upstream checkout --detach $commit

$settings = Join-Path $upstream 'settings.gradle.kts'
if (-not (Select-String -Path $settings -Pattern 'anime-engine' -Quiet)) {
  Add-Content -Path $settings -Value @'

// Added by ProMa-Engines setup.ps1
include(":anime-engine")
project(":anime-engine").projectDir = file("../engine")
'@
}
# Pin the android-jar Maven repo to the exact commit matching Suwayomi $commit so upstream
# updates to the moving android-jar branch never break reproducible builds.
$buildGradle = Join-Path $upstream 'build.gradle.kts'
$buildContent = Get-Content -Path $buildGradle -Raw
$pinnedContent = $buildContent.Replace(
  'Suwayomi-Server/raw/android-jar/',
  'Suwayomi-Server/raw/8d4db0594605e6567a39e4537564d9b5e7e90b7e/'
)
if ($pinnedContent -ne $buildContent) {
  Set-Content -Path $buildGradle -Value $pinnedContent -NoNewline
}

# Suwayomi's server module runs the Kotlin compiler out of its default heap.
Set-Content -Path (Join-Path $upstream 'gradle.properties') -Value @'
org.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g
kotlin.daemon.jvmargs=-Xmx4g
'@

Write-Host "Ready. Run from $upstream :"
Write-Host '  .\gradlew.bat :anime-engine:probe --args="<path or URL of an Aniyomi .apk>"'
