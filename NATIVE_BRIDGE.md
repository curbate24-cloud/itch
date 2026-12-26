# Native Android Bridge Contract (Phase 3A)

This document specifies the JavaScript-to-Kotlin Capacitor bridge (`ItchNativeBridge`) added in Phase 3A. It keeps `MainActivity.java` unchanged aside from plugin registration, keeps browser fallback behavior identical, and keeps desktop Electron untouched.

## Architecture

- **Kotlin plugin:** `android/app/src/main/kotlin/io/itch/unofficial/app/ItchNativeBridgePlugin.kt` (`@CapacitorPlugin(name = "ItchNativeBridge")`)
- **Plugin registration:** `registerPlugin(ItchNativeBridgePlugin.class);` in `MainActivity.java` before `super.onCreate(savedInstanceState)`
- **Kotlin toolchain:** `org.jetbrains.kotlin:kotlin-gradle-plugin:2.2.20` with `kotlin { jvmToolchain(21) }` (matches AGP `8.13.0`, Gradle `8.14.3`, JDK `21`, and Capacitor `8`)
- **TypeScript adapter:** `src/web/native-bridge.ts`
- **Shared error types:** `src/web/errors.ts` (`NativeBridgeError`, `ButlerUnavailableError`, `UnsupportedInBrowserError`, `deserializeNativeError`)
- **Bridge consumer:** `src/web/bridge.ts` (and `actions.openInExternalBrowser` in `src/web/reactors/index.ts`)

## Lifecycle & Threading

- Background work (`getPlatformInfo`, `sysinfoReport`, `getUserCacheSize`) runs on a single daemon thread (`Executors.newSingleThreadExecutor`) so the Android main thread is never blocked.
- `handleOnDestroy()` marks `destroyed = true` and calls `executor.shutdownNow()`, avoiding leaks or work after activity teardown.
- `openExternalUrl` validates the URL before dispatching `Intent.ACTION_VIEW` on the active `Activity` UI thread, guarded against finishing/destroyed activities, `ActivityNotFoundException`, and `SecurityException`.
- `getUserCacheSize` iterates `context.cacheDir` with an explicit stack (no recursion overflow), guards canonical paths to stay inside `cacheDir`, and skips symbolic links.

## Serialized Error Contract

All rejections from `ItchNativeBridgePlugin` use `call.reject(message, code, data)` with:

```json
{
  "code": "NOT_IMPLEMENTED | UNSUPPORTED_ON_PLATFORM | BUTLER_UNAVAILABLE | INVALID_URL | NO_ACTIVITY_HANDLER | IO_ERROR",
  "capability": "<upstream capability name>",
  "message": "<human-readable reason>"
}
```

On the TypeScript side, `deserializeNativeError()` converts:
- `BUTLER_UNAVAILABLE` → `ButlerUnavailableError`
- All other codes → `NativeBridgeError` (`name`, `code`, `capability`, `message`)

## Capability Matrix

| Upstream Method | Browser Behavior | Android Phase 3A Behavior | Permissions | Requires Butler? | Status / Testing |
|---|---|---|---|---|---|
| `url.parse` / `url.format` | WHATWG `URL` shim | Same JS shim | None | No | Implemented (JS) |
| `querystring.parse` / `stringify` | `URLSearchParams` shim | Same JS shim | None | No | Implemented (JS) |
| `resources.getImageURL` | `/static/images/...` | Same local asset URL | None | No | Implemented (JS) |
| `github.fetchReleases` | `fetch()` (`https://api.github.com/` only) | Same (Android WebView HTTPS) | `INTERNET` | No | Implemented (JS) |
| `electron.getApp` | `{ getName: "itch", isPackaged }` | Same contract | None | No | Implemented (JS) |
| `useragent.userAgent` | `navigator.userAgent + " itch/<ver>"` | Same contract | None | No | Implemented (JS) |
| `butlerd.createRequest` | `@itchio/butlerd/lib/support` | Same JS import | None | No | Implemented (JS) |
| `platform.getInfo` *(new)* | N/A (`isAndroidNative() === false`) | Returns `platform`, `appVersion`, `versionCode`, `sdkInt`, `release`, `primaryAbi` | None | No | Implemented (Kotlin, awaiting Gradle/device test) |
| `sysinfo.report` | Throws `UnsupportedInBrowserError` | Returns minimal non-sensitive `Build` OS/CPU fields (no serial/Android ID/IMEI/fingerprint); graphics returns honest unsupported string | None | No | Implemented (Kotlin, awaiting Gradle/device test) |
| `electron.getUserCacheSize` | Throws `UnsupportedInBrowserError` | Returns recursive byte size of app-private `context.cacheDir` | None | No | Implemented (Kotlin, awaiting Gradle/device test) |
| `actions.openInExternalBrowser` | `window.open` (`http`/`https`/`mailto`) | Native `ACTION_VIEW` + `CATEGORY_BROWSABLE`; strictly allows absolute `http://` and `https://` URLs with non-blank host | None | No | Implemented (Kotlin, awaiting Gradle/device test) |
| `files.readAppLog` | Throws `UnsupportedInBrowserError` | Rejects `NOT_IMPLEMENTED` (awaits rotating app-private logger with bounded reads & redaction) | None | No | Deferred |
| `electron.showOpenDialog` | Throws `UnsupportedInBrowserError` | Rejects `NOT_IMPLEMENTED` (awaits SAF picker) | None (SAF later) | No | Deferred |
| `files.pathKind` | Throws `UnsupportedInBrowserError` | Rejects `NOT_IMPLEMENTED` (no raw filesystem access exposed) | None | No | Deferred |
| `butlerd.rcall` | Throws `ButlerUnavailableError` | Rejects `BUTLER_UNAVAILABLE` (awaits Butler ARM64 POC & transport) | N/A | Yes | Deferred |
| `electron.getPathForFile` | Throws `UnsupportedInBrowserError` | Throws/rejects `UNSUPPORTED_ON_PLATFORM` (sync in TS) | N/A | No | Unsupported |
| `electron.getGPUFeatureStatus` | Throws `UnsupportedInBrowserError` | Rejects `UNSUPPORTED_ON_PLATFORM` | N/A | No | Unsupported |
| `paths.legacyMarketPath` | Throws `UnsupportedInBrowserError` | Throws/rejects `UNSUPPORTED_ON_PLATFORM` (sync in TS) | N/A | No | Unsupported |
| OAuth / Downloads / APK Install | Not implemented | Not implemented | Deferred | Yes (except OAuth launch) | Deferred (later phases) |

## Security Boundaries

- **No arbitrary shell execution.**
- **No unrestricted filesystem access** (`pathKind` is deferred; `getUserCacheSize` only reads `context.cacheDir` and skips symlinks).
- **No arbitrary Android intents** (`openExternalUrl` allows only `http://` and `https://` with non-blank host, max length 2048, and no control characters).
- **No sensitive device identifiers** (`Build.SERIAL`, `ANDROID_ID`, IMEI, and `Build.FINGERPRINT` are never read).
- **No misleading empty logs** (`readAppLog` rejects `NOT_IMPLEMENTED` until real logging exists).

## Phase 3E–3F.2 SAF Bridge Contract & Status

Phase 3E–3F.2 add Storage Access Framework (SAF) directory management and bounded-memory file operations via `ItchNativeBridgePlugin.kt`, `SafDirectoryManager.kt`, `SafFileOperations.kt`, `src/web/native-bridge.ts`, `src/web/errors.ts`, and `src/web/bridge.ts` (`saf`).

### Exposed Methods & Argument Contracts

**Directory methods (Phase 3E — `uri` passed as a bare string, sent as `{ uri }`):**
- `saf.selectDirectory()` → `SafSelectDirectoryResult`
- `saf.getSelectedDirectories()` → `SafDirectoryInfo[]`
- `saf.validateDirectory(uri: string)` → `SafValidationResult` (non-string arguments such as `{ treeUri }` reject with `NativeBridgeError("INVALID_ARGUMENT", "saf.validateDirectory", ...)`)
- `saf.releaseDirectoryPermission(uri: string)` → `SafReleaseResult`

**File-operation methods (Phase 3F.1/3F.2 — options object with `treeUri`):**
- `saf.listFiles({ treeUri })` → `SafListFilesResult`
- `saf.createFile({ treeUri, name, mimeType? })` → `SafCreateFileResult` (default `mimeType: "text/plain"`)
- `saf.writeUtf8({ treeUri, fileUri, content })` → `SafWriteFileResult` (`""` allowed; missing `content` resolves `ok: false, errorCode: "INVALID_ARGUMENT"`)
- `saf.readUtf8({ treeUri, fileUri, maxBytes?, operationId? })` → `SafReadFileResult` (default `maxBytes: 1 MiB`, valid `1..4 MiB`)
- `saf.copyFile({ treeUri, sourceFileUri, destinationName, mimeType?, bufferSize?, expectedSha256?, operationId? })` → `SafCopyFileResult` (default `mimeType: "application/octet-stream"`, `bufferSize: 64 KiB`, valid `1 KiB..1 MiB`)
- `saf.deleteFile({ treeUri, fileUri })` → `SafDeleteFileResult`
- `saf.cancelSafOperation({ operationId })` → `{ cancelled, operationId }` (rejects `INVALID_OPERATION_ID` via `rejectTyped` with capability `"saf.cancelOperation"`)

Structured SAF error codes: `INVALID_URI`, `INVALID_NAME`, `PERMISSION_DENIED`, `MISSING_DOCUMENT`, `NOT_A_DIRECTORY`, `NOT_A_FILE`, `FILE_EXISTS`, `FILE_TOO_LARGE`, `CANCELLED`, `PROVIDER_ERROR`, `PICKER_ALREADY_ACTIVE`, `INVALID_ARGUMENT`, `INVALID_OPERATION_ID`, `OPERATION_ALREADY_ACTIVE`, `IO_ERROR`.

Capability alignment: `saf.cancelSafOperation` uses capability `"saf.cancelOperation"` consistently across `src/web/bridge.ts`, `src/web/native-bridge.ts`, and `ItchNativeBridgePlugin.kt`.

### Temporary Debug-Only Exposure (`window.__safTest`)

- In `src/web/index.tsx`, the real exported `saf` object is attached to `window.__safTest` **only** when compile-time `__ANDROID_DEBUG_SAF__` is `true` (set via `build-web.mjs --android-debug`, invoked by `bun run compile:web:android-debug`, `bun run android:apk:debug`, and `.github/workflows/android-debug.yml`) **and** runtime `isAndroidNative()` is `true`.
- It is compiled out completely in production builds (`bun run compile:web` and `bun run android:sync`), and `scripts/check-web-bundle.mjs --prod` fails if `"__safTest"` appears in the production bundle.
- Remove after Phase 3F.2 follow-up testing is complete (delete the `import { saf }` and `__ANDROID_DEBUG_SAF__` guard from `src/web/index.tsx`).

### Phase 3F.2 Verification Summary

- **Automated checks (local container, no JDK/Android SDK/ADB):** `ts-check:web` PASS, `ts-check` PASS, `bun run test` **83/83** passed (7 suites, 0 failed, 0 skipped), `compile` PASS, `android:sync` PASS (`591.8 KB`, `?scene=hub` and `__safTest` stripped), `android:doctor` PASS.
- **Physical-device WebView verification (via Chrome DevTools + `window.__safTest`):**
  - All 11 `saf.*` methods exposed.
  - `validateDirectory(uriString)` returned `valid: true`, `status: "valid"`, persisted read/write `true`, `exists: true`, `isDirectory: true`, `canRead: true`, `canWrite: true`.
  - `listFiles`, `createFile`, `writeUtf8`, `readUtf8` (55 bytes, SHA-256 `a2a52ad4983f90ba921872a525762c10ca0b0258afc4d0dbc10500e9c244de26`), `copyFile`, overwrite rejection (`ok: false`; exact error code was not preserved in captured console output), `deleteFile`, and final directory cleanup verified (only original 197,681,919-byte APK remained).
  - Cancellation and duplicate active operation ID tested against the 197,681,919-byte APK: duplicate returned `{ ok: false, status: "error", errorCode: "OPERATION_ALREADY_ACTIVE", errorMessage: "A SAF operation with this operationId is already active." }`, `cancelSafOperation` returned `{ cancelled: true, operationId: "phase-3f2-cancel-1798308575986" }`, and the first copy resolved with `ok: false`, `status: "cancelled"`, `bytesCopied: 0`, `destination: null` with no leftover destination file. A second duplicate-operation test independently confirmed `OPERATION_ALREADY_ACTIVE`.
- **Known Limitations:**
  - Cancellation succeeded before any bytes were copied (`bytesCopied: 0`). Cancellation **after nonzero bytes have been copied** and **partial-byte destination cleanup** through the JS bridge were **not** verified in Phase 3F.2. (Native `SafFileOperationsTest.realSafDirectory_largeFile8MiBStreamingCopyCancellationAndCleanup` previously exercised mid-stream cancellation at the Kotlin layer.)
  - Overwrite rejection returned `ok: false`, but the exact `errorCode` was not preserved in the earlier console capture.
  - No React UI consumes `saf.*` file operations yet; browser/desktop fallbacks throw `UnsupportedInBrowserError`.
  - `readUtf8` is capped at `4 MiB` across the bridge; cancellation is cooperative at chunk boundaries.
  - `bun run android:apk:debug` includes `window.__safTest` for verification; `bun run android:sync` produces the production-clean bundle without it.
