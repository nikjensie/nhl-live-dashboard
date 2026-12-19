#!/bin/zsh
# Bygger den signerade release-APK:n och lägger upp den som GitHub-release "app-b<versionCode>".
# Appens uppdaterare (Updater.java) hittar den och erbjuder installation. Webbdelen behöver ingen
# release: den laddas från Vercel. Kräver att allt är committat och pushat.
#   zsh scripts/release-android.sh "vad som är nytt"
set -e
cd "$(dirname "$0")/.."
if [[ -n "$(git status --porcelain)" ]]; then echo "Committa först (arbetskatalogen är inte ren)."; exit 1; fi
[[ -f app/android/keystore.properties ]] || { echo "app/android/keystore.properties saknas (release-nyckeln)."; exit 1; }
git push -q
CODE=$(git rev-list --count HEAD)
export JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home}"
(cd app && unset RINKSIDE_DEV_URL && npx cap sync android >/dev/null)
(cd app/android && ./gradlew assembleRelease --console=plain -q)
OUT="app/android/app/build/outputs/apk/release/rinkside-1.$CODE.apk"
cp app/android/app/build/outputs/apk/release/app-release.apk "$OUT"
NOTES="${1:-$(git log -1 --format=%s)}"
gh release create "app-b$CODE" "$OUT" --title "Rinkside 1.$CODE" --notes "$NOTES"
echo "Release app-b$CODE klar."
