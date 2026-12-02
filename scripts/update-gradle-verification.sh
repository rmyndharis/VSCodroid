#!/usr/bin/env bash
set -euo pipefail

# Rewrites android/gradle/verification-metadata.xml, the checksums Gradle holds every
# dependency, plugin and build tool to.
#
#   scripts/update-gradle-verification.sh
#
# Run it on every dependency bump: any change to android/gradle/libs.versions.toml, to a
# dependency or plugin in a *.gradle.kts file, to the Android Gradle Plugin or to the Gradle
# wrapper, since a Gradle job that meets an artifact the file does not name fails with
# "Dependency verification failed", on every runner at once. Commit the file with the bump.
#
# The file is written from nothing, not added to, so that an entry for a version nobody
# resolves any more does not stay behind. What is resolved is every configuration the CI jobs
# build: the debug app and its instrumented tests, the unit tests, lint, the shrinker and
# resource shrinker (r8.yml), and the release APK and bundle (release.yml), so that the
# release-only tooling (bundletool, apksig, the signing and packaging libraries) is named
# before the tag that would otherwise be the first to resolve it. Then every other configuration
# that can be resolved on its own is resolved, which adds what no CI task asks for: JaCoCo, for
# the coverage report a contributor is told to run. That is done in a copy of the
# working tree with stub assets, which is also the state lint.yml and r8.yml build in: the
# real asset tree would be packaged twice over for nothing, and nothing here reads it. The
# release tasks need a signing key, and are given one made for the run and deleted after.
#
# Gradle writes the artifacts THIS machine resolves, and the Android Gradle Plugin picks its
# aapt2 by operating system, so the file holds only this OS's jar. CI is Linux and developers
# are on macOS, so the jars of both are added, each downloaded from Google's Maven repository
# and hashed here. Nothing else in the graph depends on the operating system: resolved on Linux
# (JDK 17, linux/amd64) against a file written on macOS, Gradle named the same artifacts, and the
# aapt2 jar it wrote there has the hash this adds.
#
# Needs the Android SDK (android/local.properties, or ANDROID_HOME), a JDK (JAVA_HOME, or keytool
# on the PATH), network access, and git. It starts from an empty Gradle home, so it downloads
# everything again and takes minutes. The result is a diff to read: a dependency that moved
# should move its own lines and nothing else.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
META=android/gradle/verification-metadata.xml
# The unit test class run to make Gradle resolve the test runtime classpath: any small class
# does, and one that no longer exists makes Gradle say "No tests found" naming it.
TEST_CLASS="com.vscodroid.util.ServerLogTest"

for tool in git python3 tar; do
    command -v "$tool" >/dev/null 2>&1 || { echo "  ERROR: $tool is needed and was not found" >&2; exit 1; }
done
# The JDK's keytool, from the PATH or from the JDK Gradle itself runs on.
KEYTOOL="$(command -v keytool || true)"
if [ -z "$KEYTOOL" ] && [ -x "${JAVA_HOME:-/nonexistent}/bin/keytool" ]; then KEYTOOL="$JAVA_HOME/bin/keytool"; fi
[ -n "$KEYTOOL" ] || { echo "  ERROR: keytool is needed: put a JDK on the PATH or set JAVA_HOME" >&2; exit 1; }

WORK="$(mktemp -d)"
# The daemon the runs below start keeps writing into its Gradle home until it is stopped, which
# left the directory behind. Only a daemon of this script's own home is ever stopped: `--stop`
# in the default home would end the daemons of every other build on the machine. It can still be
# writing for a moment after it was told to stop, so the removal is retried, and a directory that
# stays is reported and never turns a finished run into a failed one.
cleanup() {
    if [ "${GRADLE_USER_HOME:-}" = "$WORK/gradle-home" ] && [ -x "$WORK/android/gradlew" ]; then
        (cd "$WORK/android" && ./gradlew --stop >/dev/null 2>&1) || true
    fi
    for _ in 1 2 3 4 5 6; do
        rm -rf "$WORK" 2>/dev/null && return 0
        sleep 2
    done
    echo "  note: $WORK could not be removed completely; delete it by hand" >&2
    return 0
}
trap cleanup EXIT

# The working tree as a checkout would hold it: every file git tracks or would track, uncommitted
# edits to them included, and no build output, packaged asset or downloaded tree.
echo "=== Copying the working tree ==="
git -C "$ROOT_DIR" ls-files -z --cached --others --exclude-standard \
    | while IFS= read -r -d '' file; do
        if [ -e "$ROOT_DIR/$file" ]; then printf '%s\0' "$file"; fi
      done \
    | tar -C "$ROOT_DIR" --null -T - -cf - \
    | tar -C "$WORK" -xf -

cd "$WORK/android"
# The stubs lint.yml writes: Gradle wants the directories and one jniLibs file to configure,
# and the asset packs want their asset directories for a bundle.
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/assets/vscode-reh/out \
         app/src/main/assets/usr app/src/main/assets/extensions
printf '\x7fELF' > app/src/main/jniLibs/arm64-v8a/libnode.so
dd if=/dev/zero bs=1 count=60 >> app/src/main/jniLibs/arm64-v8a/libnode.so 2>/dev/null
for pack in toolchain_*; do
    mkdir -p "$pack/src/main/assets"
    : > "$pack/src/main/assets/.keep"
done
if [ -f "$ROOT_DIR/android/local.properties" ]; then
    cp "$ROOT_DIR/android/local.properties" local.properties
elif [ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; then
    printf 'sdk.dir=%s\n' "${ANDROID_HOME:-$ANDROID_SDK_ROOT}" > local.properties
else
    echo "  ERROR: no Android SDK: android/local.properties is absent and ANDROID_HOME is not set" >&2
    exit 1
fi

# A key for the release tasks, which refuse to run without one. It signs nothing that leaves
# this directory and goes with it.
password="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
"$KEYTOOL" -genkeypair -keystore "$WORK/throwaway.p12" -storetype PKCS12 -alias throwaway -keyalg RSA \
    -keysize 2048 -validity 1 -storepass "$password" -keypass "$password" \
    -dname "CN=Throwaway,OU=Local,O=Local,L=Local,ST=Local,C=US" >/dev/null 2>&1
export VSCODROID_KEYSTORE_FILE="$WORK/throwaway.p12" VSCODROID_KEYSTORE_PASSWORD="$password"
export VSCODROID_KEY_ALIAS=throwaway VSCODROID_KEY_PASSWORD="$password"

# A Gradle home of its own, empty. Gradle records the files it resolves during the run, and keeps
# what it parsed of a module's POM and metadata in a cache, so a warm home does not look at the
# parent POMs and BOMs again: a run on this machine's own home left out eight of them (guava-parent,
# kotlinx-coroutines-bom, junit-bom), which a cold runner then fails on. Cold, it resolves what a
# cold runner resolves.
export GRADLE_USER_HOME="$WORK/gradle-home"

echo
echo "=== Resolving every configuration the CI jobs build (cold Gradle home: this downloads everything) ==="
rm -f gradle/verification-metadata.xml
./gradlew --write-verification-metadata sha256 --continue --console=plain \
    -Pvscodroid.stubAssets=true \
    :app:assembleDebug \
    :app:assembleDebugAndroidTest \
    :app:testDebugUnitTest --tests "$TEST_CLASS" \
    :app:lint \
    :app:optimizeReleaseResources :app:lintVitalRelease \
    :app:assembleRelease :app:bundleRelease

# What no task above asks for but a person can: the instrumented test runner, and JaCoCo for the
# coverage report (`-PvscodroidCoverage`, which docs/07-TESTING_STRATEGY.md tells a contributor to
# run). Every configuration that can be resolved on its own is resolved, and the only failure let
# through is a configuration that cannot choose among the app's own variants without the
# attributes of a task, which the build above resolved: a download that failed, or anything else,
# ends the run before a file is written.
cat > "$WORK/resolve-all.init.gradle" <<'GRADLE'
allprojects {
    tasks.register("resolveEveryConfiguration") {
        doLast {
            def resolved = 0
            def left = []
            project.configurations.toList().each { configuration ->
                if (configuration.canBeResolved) {
                    try {
                        configuration.resolve()
                        resolved++
                    } catch (Throwable error) {
                        def selection = false
                        for (def cause = error; cause != null; cause = cause.cause) {
                            if (cause.getClass().simpleName == "ArtifactSelectionException") selection = true
                        }
                        if (!selection) throw error
                        left << configuration.name
                    }
                }
            }
            println "resolveEveryConfiguration ${project.path}: ${resolved} resolved, left to the build: ${left}"
        }
    }
}
GRADLE
echo
echo "=== Resolving every other configuration (instrumented tests, coverage) ==="
./gradlew -I "$WORK/resolve-all.init.gradle" --write-verification-metadata sha256 --console=plain \
    -Pvscodroid.stubAssets=true -PvscodroidCoverage resolveEveryConfiguration

echo
echo "=== Adding the aapt2 of the other operating systems ==="
python3 - "gradle/verification-metadata.xml" <<'PY'
import hashlib
import pathlib
import re
import sys
import urllib.request

path = pathlib.Path(sys.argv[1])
text = path.read_text(encoding="utf-8")
block = re.search(r'(<component group="com\.android\.tools\.build" name="aapt2" version="([^"]+)">\n)(.*?)(      </component>\n)',
                  text, re.S)
if not block:
    sys.exit("no aapt2 component in the file: the Android Gradle Plugin resolved none, so there is nothing to extend")
version = block.group(2)
entry = re.compile(r'         <artifact name="([^"]+)">\n            <sha256 value="([0-9a-f]{64})" origin="([^"]*)"/>\n         </artifact>\n')
found = {m.group(1): (m.group(2), m.group(3)) for m in entry.finditer(block.group(3))}
if not found or sum(len(m.group(0)) for m in entry.finditer(block.group(3))) != len(block.group(3)):
    sys.exit("the aapt2 component is not in the shape Gradle writes, so it is left alone")
base = "https://dl.google.com/android/maven2/com/android/tools/build/aapt2/%s/aapt2-%s-%s.jar"
for system in ("linux", "osx"):
    name = f"aapt2-{version}-{system}.jar"
    if name in found:
        print(f"  {name}: written by Gradle on this machine")
        continue
    with urllib.request.urlopen(base % (version, version, system), timeout=300) as response:
        digest = hashlib.sha256(response.read()).hexdigest()
    found[name] = (digest, "Downloaded from dl.google.com by scripts/update-gradle-verification.sh")
    print(f"  {name}: {digest}")
body = "".join(f'         <artifact name="{name}">\n            <sha256 value="{digest}" origin="{origin}"/>\n'
               f'         </artifact>\n' for name, (digest, origin) in sorted(found.items()))
path.write_text(text[:block.start(3)] + body + text[block.end(3):], encoding="utf-8")
PY

cp gradle/verification-metadata.xml "$ROOT_DIR/$META"
echo
echo "  wrote $META: $(grep -c '<component ' "$ROOT_DIR/$META") components, $(grep -c '<artifact ' "$ROOT_DIR/$META") artifacts"
echo "  Read the diff (git diff -- $META) before committing it."
