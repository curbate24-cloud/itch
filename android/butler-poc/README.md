# Butler Android ARM64 Proof of Concept (Isolated)

This directory is an **isolated Phase 3B/3C feasibility proof of concept** for running the official [`itchio/butler`](https://github.com/itchio/butler) daemon (pinned commit `92d7dd6`) on Android `arm64-v8a`.

Nothing in this directory is wired into `android/app/`, `src/web/`, `src/renderer/`, or the Electron desktop app.

## Static Verification Status (PASSED)

The `libbutler.so` produced by GitHub Actions run `51948131628` (`butler-android-arm64-poc`) passed static ELF inspection:

- `ELF64`, `AArch64`, `DYN` PIE (`FLAGS_1: NOW PIE`)
- Interpreter: `/system/bin/linker64`
- Android API `24`, NDK `r27c`
- `NEEDED`: `liblog.so`, `libdl.so`, `libm.so`, `libc.so` (no glibc / Linux dynamic linker)
- All 4 `LOAD` segments aligned to `0x4000` (16 KB page-size compatible)
- Raw binary SHA-256: `a8b404080ea2991c691b761297805d9e0c357ba0af9152b9e7f64f970ad39396`

## Contents

- `build-butler-arm64.sh` — Reproducible Go + NDK cross-compilation script.
- `patches/0001-android-getapppath.patch` — Optional minimal patch for `butlerd/getapppath_others.go`.
- `smoke-test-stdio.py` — Shell-level stdio JSON-RPC 2.0 smoke test.
- `harness/ButlerPocRunner.kt` — Hardened Kotlin runner featuring:
  - Bounded per-RPC timeouts via a background reader thread + `LinkedBlockingQueue.poll(...)`
  - Reliable stream/process cleanup in `finally` / `Closeable`
  - 64-bit JSON-RPC IDs (`AtomicLong` / `optLong`)
  - Nullable `"result"` handling
  - EOF/read-error/timeout diagnostics including exit code, notifications, and `stderr` tail
  - SHA-256 guard against `a8b404080ea2991c691b761297805d9e0c357ba0af9152b9e7f64f970ad39396`
  - `runFullValidationSuite()`:
    1. `first-boot` cycle: `Version.Get` → `Profile.List` → `System.StatFS` → `Meta.Shutdown` (exit `0`)
    2. `restart` cycle on the same app-private SQLite DB (`butler.db`)
    3. Unknown RPC method error (`-32601`) check without killing the daemon
    4. Real bounded hang timeout against blocking `Meta.Flow` + forced teardown
    5. Unexpected termination (`destroyForcibly()` / `SIGKILL`) + fast-failing post-kill RPC
    6. Clean post-fault restart recovery cycle (exit `0`)
- `test-app/` — Completely separate disposable Android Gradle app (`io.itch.unofficial.butlerpoc.testapp`) with:
  - `packaging { jniLibs { useLegacyPackaging = true } }` + `android:extractNativeLibs="true"`
  - `verifyButlerBinary` Gradle task asserting exact `libbutler.so` SHA-256 before build
  - `MainActivity.kt` (runs suite on launch, prints report, persists `filesDir/butler-poc-report.json`, logs `ButlerPocTest`)
  - `ButlerPocInstrumentedTest.kt` (JUnit4 `am instrument` runner)

## Building the Disposable Test APKs

### Option A: Manual GitHub Actions (reuses existing artifact — no Butler rebuild)
Run `.github/workflows/butler-poc-test-app.yml` via `workflow_dispatch` with default `source_run_id: 51948131628`, then download `butler-poc-test-app-apks`.

### Option B: Local Gradle / Android Studio
1. Copy the verified `libbutler.so` into `android/butler-poc/test-app/app/src/main/jniLibs/arm64-v8a/libbutler.so`.
2. Build both APKs:
   ```bash
   cd android/butler-poc/test-app
   gradle assembleDebug assembleDebugAndroidTest --no-daemon
   ```

## Running on a Real `arm64-v8a` Android Device or ARM64 Emulator

```bash
# 1. Clear old logcat and install both disposable APKs
adb logcat -c
adb install -r app-debug.apk
adb install -r app-debug-androidTest.apk

# 2. Run automated instrumented test inside real untrusted_app sandbox
adb shell am instrument -w \
  -e class io.itch.unofficial.butlerpoc.testapp.ButlerPocInstrumentedTest \
  io.itch.unofficial.butlerpoc.testapp.test/androidx.test.runner.AndroidJUnitRunner

# 3. Capture full structured report and SELinux/Butler logcat
adb shell run-as io.itch.unofficial.butlerpoc.testapp \
  cat files/butler-poc-instrumented-report.json > butler-poc-report.json
adb logcat -d -v time | grep -iE "ButlerPocTest|butler|avc: denied|linker64" > butler-poc-logcat.txt
```

Or launch the app UI directly (`adb shell am start -n io.itch.unofficial.butlerpoc.testapp/.MainActivity`) and read `files/butler-poc-report.json`.

## Runtime Verification Status

- Static ELF inspection (`libbutler.so`): **PASS** (external verification reported by user)
- Disposable test app & hardened runner: **READY** (local build/device execution not possible in this container — no `adb`, JDK `21`, Android SDK, or Gradle installed)
- Actual `arm64-v8a` Android runtime execution: **NOT YET RUN**
- Runtime GO / NO-GO verdict: **PENDING device test results**
