#!/usr/bin/env bash
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
: "${OPENHONGGUO_OUT_DIR:?Set OPENHONGGUO_OUT_DIR to the output directory}"
if [[ -z "${ANDROID_HOME:-}" ]]; then
  LOCAL_PROPERTIES="$PROJECT_ROOT/local.properties"
  if [[ -f "$LOCAL_PROPERTIES" ]]; then
    ANDROID_HOME="$(sed -n 's/^sdk.dir=//p' "$LOCAL_PROPERTIES" | head -n 1)"
    export ANDROID_HOME
  fi
fi
: "${ANDROID_HOME:?Set ANDROID_HOME or configure sdk.dir in kotlin-tv/local.properties}"

mapfile -t OPENHONGGUO_PIN < <(python3 - "$PROJECT_ROOT/UPSTREAM_COMPONENTS.json" <<'PY'
import json, pathlib, sys
component = json.loads(pathlib.Path(sys.argv[1]).read_text())["components"]["openhongguo"]
print(component["releaseTag"])
print(component["commit"])
print(component["version"])
PY
)
if [[ "${#OPENHONGGUO_PIN[@]}" -ne 3 ]]; then
  echo "Invalid OpenHongguo pin in UPSTREAM_COMPONENTS.json" >&2
  exit 2
fi
readonly OPENHONGGUO_TAG="${OPENHONGGUO_PIN[0]}"
readonly OPENHONGGUO_COMMIT="${OPENHONGGUO_PIN[1]}"
readonly OPENHONGGUO_VERSION="${OPENHONGGUO_PIN[2]}"
export OPENHONGGUO_VERSION
readonly GOMOBILE_VERSION="v0.0.0-20261011034528-197770444867"
readonly NDK_VERSION="27.1.12297006"
OUT_DIR="$(mkdir -p "$OPENHONGGUO_OUT_DIR" && cd "$OPENHONGGUO_OUT_DIR" && pwd)"

# Use the supplied checkout in CI, or fetch the exact upstream tag for local Gradle builds.
if [[ -n "${OPENHONGGUO_SOURCE_DIR:-}" ]]; then
  SOURCE_DIR="$(cd "$OPENHONGGUO_SOURCE_DIR" && pwd)"
else
  SOURCE_DIR="$OUT_DIR/source"
  if [[ ! -d "$SOURCE_DIR/.git" ]]; then
    rm -rf "$SOURCE_DIR"
    git clone --depth 1 --branch "$OPENHONGGUO_TAG" https://github.com/beilunyang/openhongguo.git "$SOURCE_DIR"
  fi
fi
ACTUAL_COMMIT="$(git -C "$SOURCE_DIR" rev-parse HEAD)"
if [[ "$ACTUAL_COMMIT" != "$OPENHONGGUO_COMMIT" ]]; then
  echo "OpenHongguo source mismatch: expected $OPENHONGGUO_COMMIT, got $ACTUAL_COMMIT" >&2
  exit 2
fi

# Pin the NDK version used for gomobile and for ELF validation.
# setup-android may export ANDROID_NDK_HOME for a different preinstalled NDK;
# do not let that default override the version installed by this workflow.
ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
export ANDROID_NDK_HOME
if [[ ! -d "$ANDROID_NDK_HOME" ]]; then
  echo "Android NDK $NDK_VERSION is required at $ANDROID_NDK_HOME" >&2
  exit 2
fi

# gomobile has a Go 1.26 toolchain requirement (declared by upstream go.mod).
command -v go >/dev/null || { echo "Go 1.26.0 is required to build OpenHongguo" >&2; exit 2; }
if [[ "$(go env GOVERSION)" != "go1.26.0" ]]; then
  echo "Go 1.26.0 is required; found $(go env GOVERSION)" >&2
  exit 2
fi
if ! command -v gomobile >/dev/null || ! command -v gobind >/dev/null; then
  go install "golang.org/x/mobile/cmd/gomobile@$GOMOBILE_VERSION" "golang.org/x/mobile/cmd/gobind@$GOMOBILE_VERSION"
  export PATH="$(go env GOPATH)/bin:$PATH"
fi
command -v gomobile >/dev/null || { echo "gomobile installation failed" >&2; exit 2; }
gomobile init

# Never patch the caller-supplied checkout: build from a disposable copy.
BUILD_SOURCE_DIR="$OUT_DIR/build-source"
rm -rf "$BUILD_SOURCE_DIR"
cp -a "$SOURCE_DIR" "$BUILD_SOURCE_DIR"
MOBILE_DIR="$BUILD_SOURCE_DIR/bindings/mobile"
BUILD_SCRIPT="$MOBILE_DIR/build.sh"
AAR="$MOBILE_DIR/android/build/outputs/aar/openhongguo-release.aar"

# Add 16KB ELF PT_LOAD and common-page alignment to the Android gomobile external linker.
python3 - "$BUILD_SCRIPT" <<'PY'
import pathlib, sys
path = pathlib.Path(sys.argv[1])
text = path.read_text(encoding="utf-8")
old = '-trimpath -ldflags="-s -w" -o "$out/android/core.aar" .'
new = '-trimpath -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384,-z,common-page-size=16384" -o "$out/android/core.aar" .'
if text.count(old) != 1:
    raise SystemExit(f"expected exactly one Android gomobile link invocation, found {text.count(old)}")
path.write_text(text.replace(old, new), encoding="utf-8")
PY

(cd "$MOBILE_DIR" && ./build.sh android)
test -s "$AAR"

# Inspect every prebuilt native library before Gradle may consume the AAR.
python3 - "$AAR" "$OUT_DIR" "$ANDROID_NDK_HOME" "$SOURCE_DIR" <<'PY'
import hashlib, json, os, pathlib, shutil, subprocess, sys, tempfile, zipfile
aar = pathlib.Path(sys.argv[1])
out = pathlib.Path(sys.argv[2])
ndk = pathlib.Path(sys.argv[3])
source = pathlib.Path(sys.argv[4])
readers = sorted((ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-readelf"))
if not readers:
    raise SystemExit(f"llvm-readelf not found under {ndk}")
readelf = readers[0]

with tempfile.TemporaryDirectory(prefix="openhongguo-aar-") as temp:
    root = pathlib.Path(temp)
    with zipfile.ZipFile(aar) as archive:
        native = [name for name in archive.namelist() if name.startswith("jni/") and name.endswith("/libgojni.so")]
        if not native:
            raise SystemExit("AAR contains no jni/*/libgojni.so")
        alignments = {}
        for name in native:
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(name))
            output = subprocess.check_output([str(readelf), "-lW", str(target)], text=True)
            loads = []
            for line in output.splitlines():
                fields = line.split()
                if fields and fields[0] == "LOAD":
                    try:
                        loads.append(int(fields[-1], 16))
                    except (ValueError, IndexError):
                        raise SystemExit(f"cannot parse PT_LOAD alignment in {name}: {line}")
            if not loads:
                raise SystemExit(f"no PT_LOAD program headers found in {name}")
            alignments[name] = loads
            bad = [value for value in loads if value < 0x4000]
            if bad:
                rendered = ", ".join(hex(value) for value in bad)
                raise SystemExit(f"{name} is not 16KB ELF aligned; bad PT_LOAD alignments: {rendered}")
    expected_abis = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
    actual_abis = {name.split("/")[1] for name in native}
    if actual_abis != expected_abis:
        raise SystemExit(f"unexpected AAR ABI set: {sorted(actual_abis)}")
    source_commit = subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip()
    version = os.environ.get("OPENHONGGUO_VERSION", "")
    if not version:
        raise SystemExit("OPENHONGGUO_VERSION is required from UPSTREAM_COMPONENTS.json")
    copied = out / f"openhongguo-{version}-android-16kb.aar"
    shutil.copy2(aar, copied)
    digest = hashlib.sha256(copied.read_bytes()).hexdigest()
    manifest = {
        "upstream": "https://github.com/beilunyang/openhongguo",
        "version": "v" + version,
        "sourceCommit": source_commit,
        "ndk": ndk.name,
        "artifact": copied.name,
        "sha256": digest,
        "jniLibraries": alignments,
        "loadAlignmentMinimum": "0x4000",
        "linkerFlags": ["-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384"],
        "note": "This verified AAR is consumed by hongguoTV Gradle builds.",
    }
    (out / "openhongguo-16kb-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (out / "SHA256SUMS").write_text(f"{digest}  {copied.name}\n", encoding="ascii")
    print(json.dumps(manifest, ensure_ascii=False, indent=2))
PY

echo "Verified 16KB-aligned OpenHongguo AAR: $OUT_DIR/openhongguo-0.4.1-android-16kb.aar"
