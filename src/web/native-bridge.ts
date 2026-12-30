import {
  Capacitor,
  PluginListenerHandle,
  registerPlugin,
} from "@capacitor/core";
import type { PathKind, SysinfoReport } from "common/ipc-types";
import {
  deserializeNativeError,
  NativeBridgeError,
  type NativeBridgeErrorCode,
} from "./errors";

export type NativeCapabilityStatus = "implemented" | "deferred" | "unsupported";

export type ButlerDaemonState =
  | "stopped"
  | "starting"
  | "running"
  | "stopping"
  | "failed";

export interface NativePlatformInfo {
  platform: "android";
  appVersion: string;
  versionCode: number;
  sdkInt: number;
  release: string;
  primaryAbi: string;
}

export interface ButlerStatus {
  state: ButlerDaemonState;
  running: boolean;
  pid: number | null;
  instanceGeneration: number;
  startedAtMs: number | null;
  version: string | null;
  versionString: string | null;
  dbPath: string;
  binaryPath: string;
  binaryPresent: boolean;
  binaryExecutable: boolean;
  binarySha256: string | null;
  lastExitCode: number | null;
  lastExitReason: string | null;
  lastError: string | null;
  activeRequestCount: number;
  stderrTail: string[];
}

export interface ButlerHealthCheckResult {
  ok: boolean;
  latencyMs: number;
  version: string | null;
  versionString: string | null;
  status: ButlerStatus;
}

export interface ButlerNotificationEvent {
  method: string;
  params: unknown;
}

export interface ButlerCallOptions {
  requestId?: string;
  timeoutMs?: number;
}

export interface ButlerRpcResponse<T = unknown> {
  id: number;
  method: string;
  elapsedMs: number;
  result: T;
}

export interface LaunchHtmlGameOptions {
  gameId: number;
  title: string;
  relativeSubdir?: string;
  safTreeUri?: string;
  safFolderName?: string;
  entryPath: string;
}

export interface LaunchHtmlGameResult {
  launched: boolean;
  entryPath: string;
  source?: "internal" | "saf";
}

export interface SafExportedFilesResult {
  ok: boolean;
  files: AndroidInstalledFile[];
  totalSizeBytes: number;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface SafDeleteDirectoryResult {
  ok: boolean;
  deleted: boolean;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface OpenInAppBrowserOptions {
  url?: string;
}

export interface InAppBrowserResult {
  closed: boolean;
  selectedGameUrl: string | null;
  openInstallHint: boolean;
}

export interface EmbeddedBrowserBounds {
  tabId?: string;
  x: number;
  y: number;
  width: number;
  height: number;
  scale?: number;
}

export interface EmbeddedBrowserShowOptions extends EmbeddedBrowserBounds {
  url?: string;
}

export interface EmbeddedBrowserState {
  tabId: string;
  url: string;
  title: string;
  loading: boolean;
  canGoBack: boolean;
  canGoForward: boolean;
  error: string | null;
  gameId: number | null;
  gameUrl: string | null;
  visible: boolean;
}

export type SafSelectionStatus =
  | "selected"
  | "cancelled"
  | "permission_denied"
  | "provider_error";

export type SafValidationStatus =
  | "valid"
  | "invalid_uri"
  | "permission_missing"
  | "permission_revoked"
  | "missing_document"
  | "not_a_directory"
  | "provider_error";

export interface SafDirectoryInfo {
  uri: string;
  displayName: string | null;
  authority: string;
  hasPersistedRead: boolean;
  hasPersistedWrite: boolean;
  persistedAtMs: number;
  exists: boolean;
  isDirectory: boolean;
  canRead: boolean;
  canWrite: boolean;
  accessible: boolean;
  status: SafValidationStatus;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface SafSelectDirectoryResult {
  status: SafSelectionStatus;
  directory: SafDirectoryInfo | null;
  code: string | null;
  message: string | null;
}

export interface SafValidationResult {
  valid: boolean;
  status: SafValidationStatus;
  uri: string;
  displayName: string | null;
  authority: string | null;
  hasPersistedRead: boolean;
  hasPersistedWrite: boolean;
  persistedAtMs: number | null;
  exists: boolean;
  isDirectory: boolean;
  canRead: boolean;
  canWrite: boolean;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface SafReleaseResult {
  released: boolean;
  uri: string;
  hadPermission: boolean;
  errorCode: string | null;
  errorMessage: string | null;
}

export type SafFileErrorCode =
  | "INVALID_URI"
  | "INVALID_NAME"
  | "PERMISSION_DENIED"
  | "MISSING_DOCUMENT"
  | "NOT_A_DIRECTORY"
  | "NOT_A_FILE"
  | "FILE_EXISTS"
  | "FILE_TOO_LARGE"
  | "CANCELLED"
  | "IO_ERROR"
  | "PROVIDER_ERROR"
  | "INVALID_ARGUMENT"
  | "INVALID_OPERATION_ID"
  | "OPERATION_ALREADY_ACTIVE";

export type SafCopyStatus = "ok" | "cancelled" | "error";

export interface SafFileEntry {
  uri: string;
  name: string;
  mimeType: string | null;
  isDirectory: boolean;
  sizeBytes: number;
  lastModifiedMs: number;
  canRead: boolean;
  canWrite: boolean;
}

export interface SafListFilesOptions {
  treeUri: string;
}

export interface SafListFilesResult {
  ok: boolean;
  files: SafFileEntry[];
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafCreateFileOptions {
  treeUri: string;
  name: string;
  mimeType?: string;
}

export interface SafCreateFileResult {
  ok: boolean;
  file: SafFileEntry | null;
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafWriteUtf8Options {
  treeUri: string;
  fileUri: string;
  content: string;
}

export interface SafWriteFileResult {
  ok: boolean;
  uri: string;
  bytesWritten: number;
  sha256: string | null;
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafReadUtf8Options {
  treeUri: string;
  fileUri: string;
  maxBytes?: number;
  operationId?: string;
}

export interface SafReadFileResult {
  ok: boolean;
  uri: string;
  content: string | null;
  bytesRead: number;
  sha256: string | null;
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafCopyFileOptions {
  treeUri: string;
  sourceFileUri: string;
  destinationName: string;
  mimeType?: string;
  bufferSize?: number;
  expectedSha256?: string;
  operationId?: string;
}

export interface SafCopyFileResult {
  ok: boolean;
  status: SafCopyStatus;
  sourceUri: string;
  destination: SafFileEntry | null;
  bytesCopied: number;
  sha256: string | null;
  partialCleanedUp: boolean | null;
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafDeleteFileOptions {
  treeUri: string;
  fileUri: string;
}

export interface SafDeleteFileResult {
  ok: boolean;
  uri: string;
  deleted: boolean;
  errorCode: SafFileErrorCode | null;
  errorMessage: string | null;
}

export interface SafCancelOperationOptions {
  operationId: string;
}

export interface SafCancelOperationResult {
  cancelled: boolean;
  operationId: string;
}

export type OAuthPhase =
  | "IDLE"
  | "PENDING"
  | "CALLBACK_RECEIVED"
  | "VALIDATING"
  | "EXCHANGING"
  | "SUCCEEDED"
  | "CANCELLED"
  | "FAILED"
  | "EXPIRED";

export interface OAuthUser {
  id: number;
  username: string;
  displayName: string;
  developer: boolean;
  pressUser: boolean;
  url: string;
  coverUrl: string;
  stillCoverUrl: string;
}

export interface OAuthProfile {
  id: number;
  lastConnected: string;
  user: OAuthUser;
}

/**
 * Secret-free OAuth session status returned from Kotlin.
 * Never includes `code`, `codeVerifier`, `state`, `authorizationUrl`, or `cookie`.
 */
export interface OAuthStatus {
  phase: OAuthPhase;
  sessionId: string | null;
  expiresAtMs: number | null;
  profile: OAuthProfile | null;
  errorCode: string | null;
  errorMessage: string | null;
  retryAllowed: boolean;
  liveEnabled: boolean;
}

export interface OAuthStartOptions {
  forceReplace?: boolean;
}

export interface OAuthStartResponse {
  phase: OAuthPhase;
  sessionId: string;
  expiresAtMs: number;
  liveEnabled: boolean;
}

export interface OAuthCancelOptions {
  sessionId?: string;
}

export type DownloadPhase =
  | "preparing"
  | "staging"
  | "verifying"
  | "exporting"
  | "completed"
  | "cancelled"
  | "failed";

export interface AndroidDownloadSnapshot {
  downloadId: string;
  displayName: string;
  phase: DownloadPhase;
  bytesTransferred: number;
  totalBytes: number;
  progress: number;
  bps: number;
  sha256: string | null;
  destinationUri: string | null;
  partialCleanedUp: boolean | null;
  errorCode: string | null;
  errorMessage: string | null;
  updatedAtMs: number;
  currentFile: string | null;
  filesCompleted: number;
  totalFiles: number;
  failedCount: number;
  folderName: string | null;
  treeUri: string | null;
  sourceSubdir: string | null;
}

export interface AndroidStorageInfo {
  availableBytes: number;
  totalBytes: number;
  stagingPath: string;
  installsPath?: string;
}

export interface AndroidInstalledFile {
  relativePath: string;
  sizeBytes: number;
}

export interface AndroidListInstalledFilesResult {
  ok: boolean;
  files: AndroidInstalledFile[];
  errorCode: string | null;
  errorMessage: string | null;
}

export interface DownloadExportToSafOptions {
  downloadId: string;
  stagedRelativePath: string;
  treeUri: string;
  destinationName: string;
  mimeType?: string;
  expectedSha256?: string;
  deleteStagedOnSuccess?: boolean;
  sourceKind?: "staging" | "installs";
}

export type SafDuplicatePolicy = "skip" | "replace" | "error";

export interface DownloadExportDirectoryToSafOptions {
  downloadId: string;
  sourceSubdir: string;
  treeUri: string;
  folderName: string;
  duplicatePolicy?: SafDuplicatePolicy;
  sourceKind?: "staging" | "installs";
}

export interface NativeCapabilitiesMap {
  getPlatformInfo: NativeCapabilityStatus;
  sysinfoReport: NativeCapabilityStatus;
  getUserCacheSize: NativeCapabilityStatus;
  openExternalUrl: NativeCapabilityStatus;
  inAppBrowser?: NativeCapabilityStatus;
  readAppLog: NativeCapabilityStatus;
  showOpenDialog: NativeCapabilityStatus;
  pathKind: NativeCapabilityStatus;
  butlerdCall: NativeCapabilityStatus;
  butlerLifecycle: NativeCapabilityStatus;
  butlerCancelAll: NativeCapabilityStatus;
  safDirectory: NativeCapabilityStatus;
  safFileOperations: NativeCapabilityStatus;
  androidDownloads: NativeCapabilityStatus;
  oauthLogin: NativeCapabilityStatus;
  getPathForFile: NativeCapabilityStatus;
  getGPUFeatureStatus: NativeCapabilityStatus;
  legacyMarketPath: NativeCapabilityStatus;
}

interface ItchNativeBridgePlugin {
  getCapabilities(): Promise<{ capabilities: NativeCapabilitiesMap }>;
  getPlatformInfo(): Promise<NativePlatformInfo>;
  sysinfoReport(): Promise<SysinfoReport>;
  getUserCacheSize(): Promise<{ bytes: number }>;
  openExternalUrl(options: {
    url: string;
  }): Promise<{ opened: boolean; url: string }>;
  openInAppBrowser(options?: OpenInAppBrowserOptions): Promise<InAppBrowserResult>;
  embeddedBrowserShow(
    options: EmbeddedBrowserShowOptions
  ): Promise<{ visible: boolean }>;
  embeddedBrowserUpdateBounds(
    options: EmbeddedBrowserBounds
  ): Promise<{ updated: boolean }>;
  embeddedBrowserHide(options?: {
    tabId?: string;
  }): Promise<{ visible: boolean }>;
  embeddedBrowserLoadUrl(options: {
    tabId?: string;
    url: string;
  }): Promise<{ loaded: boolean }>;
  embeddedBrowserGoBack(options?: {
    tabId?: string;
  }): Promise<{ handled: boolean }>;
  embeddedBrowserGoForward(options?: {
    tabId?: string;
  }): Promise<{ handled: boolean }>;
  embeddedBrowserReload(options?: {
    tabId?: string;
  }): Promise<{ reloaded: boolean }>;
  embeddedBrowserStop(options?: {
    tabId?: string;
  }): Promise<{ stopped: boolean }>;
  embeddedBrowserDestroy(options?: {
    tabId?: string;
  }): Promise<{ destroyed: boolean }>;
  readAppLog(): Promise<{ content: string }>;
  showOpenDialog(): Promise<SafSelectDirectoryResult>;
  selectDirectory(): Promise<SafSelectDirectoryResult>;
  getSelectedDirectories(): Promise<{ directories: SafDirectoryInfo[] }>;
  validateDirectory(options: { uri: string }): Promise<SafValidationResult>;
  releaseDirectoryPermission(options: {
    uri: string;
  }): Promise<SafReleaseResult>;
  listFiles(options: SafListFilesOptions): Promise<SafListFilesResult>;
  createFile(options: SafCreateFileOptions): Promise<SafCreateFileResult>;
  writeUtf8(options: SafWriteUtf8Options): Promise<SafWriteFileResult>;
  readUtf8(options: SafReadUtf8Options): Promise<SafReadFileResult>;
  copyFile(options: SafCopyFileOptions): Promise<SafCopyFileResult>;
  deleteFile(options: SafDeleteFileOptions): Promise<SafDeleteFileResult>;
  cancelSafOperation(
    options: SafCancelOperationOptions
  ): Promise<SafCancelOperationResult>;
  pathKind(options: { path: string }): Promise<{ kind: PathKind }>;
  butlerStart(): Promise<ButlerStatus>;
  butlerStop(): Promise<ButlerStatus>;
  butlerRestart(): Promise<ButlerStatus>;
  butlerStatus(): Promise<ButlerStatus>;
  butlerHealthCheck(options?: {
    timeoutMs?: number;
  }): Promise<ButlerHealthCheckResult>;
  butlerCancel(options: {
    requestId: string;
  }): Promise<{ cancelled: boolean; requestId: string }>;
  butlerCancelAll(options?: {
    reason?: string;
  }): Promise<{ cancelledCount: number }>;
  downloadExportToSaf(
    options: DownloadExportToSafOptions
  ): Promise<AndroidDownloadSnapshot>;
  downloadExportDirectoryToSaf(
    options: DownloadExportDirectoryToSafOptions
  ): Promise<AndroidDownloadSnapshot>;
  downloadListInstalledFiles(options?: {
    relativeSubdir?: string;
  }): Promise<AndroidListInstalledFilesResult>;
  downloadCancel(options: {
    downloadId: string;
  }): Promise<{ cancelled: boolean; downloadId: string }>;
  downloadList(): Promise<{ downloads: AndroidDownloadSnapshot[] }>;
  downloadClearFinished(): Promise<{ removedCount: number }>;
  downloadStorageInfo(): Promise<AndroidStorageInfo>;
  butlerdCall<T = unknown>(options: {
    method: string;
    params?: Record<string, unknown>;
    requestId?: string;
    timeoutMs?: number;
  }): Promise<ButlerRpcResponse<T>>;
  safListExportedFiles(options: {
    treeUri: string;
    folderName: string;
  }): Promise<SafExportedFilesResult>;
  safDeleteExportedDirectory(options: {
    treeUri: string;
    folderName: string;
  }): Promise<SafDeleteDirectoryResult>;
  launchHtmlGame(options: LaunchHtmlGameOptions): Promise<LaunchHtmlGameResult>;
  startOAuthLogin(options?: OAuthStartOptions): Promise<OAuthStartResponse>;
  cancelOAuthLogin(options?: OAuthCancelOptions): Promise<OAuthStatus>;
  resetOAuthSession(): Promise<OAuthStatus>;
  getOAuthStatus(): Promise<OAuthStatus>;
  addListener(
    eventName: "butlerNotification",
    listenerFunc: (event: ButlerNotificationEvent) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "butlerStateChanged",
    listenerFunc: (status: ButlerStatus) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "oauthStateChanged",
    listenerFunc: (status: OAuthStatus) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "downloadProgress",
    listenerFunc: (snapshot: AndroidDownloadSnapshot) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "embeddedBrowserState",
    listenerFunc: (state: EmbeddedBrowserState) => void
  ): Promise<PluginListenerHandle>;
  getPathForFile(): Promise<never>;
  getGPUFeatureStatus(): Promise<never>;
  legacyMarketPath(): Promise<never>;
}

const nativePlugin = registerPlugin<ItchNativeBridgePlugin>("ItchNativeBridge");

/**
 * Returns true only when executing inside the native Capacitor Android shell.
 * Always false in desktop browsers and Electron.
 */
export function isAndroidNative(): boolean {
  return (
    Capacitor.isNativePlatform() && Capacitor.getPlatform() === "android"
  );
}

async function callNative<T>(
  capability: string,
  fn: () => Promise<T>,
  butlerMethod?: string
): Promise<T> {
  try {
    return await fn();
  } catch (err) {
    throw deserializeNativeError(err, capability, butlerMethod);
  }
}

/**
 * Maps a structured SAF selection result into the string[] contract expected
 * by `electron.showOpenDialog` while preserving explicit errors.
 */
export function mapSelectResultToFilePaths(
  res: SafSelectDirectoryResult
): string[] {
  if (res.status === "selected" && res.directory?.uri) {
    return [res.directory.uri];
  }
  if (res.status === "cancelled") {
    return [];
  }
  const code: NativeBridgeErrorCode =
    res.code === "PERMISSION_DENIED" ||
    res.code === "INVALID_URI" ||
    res.code === "MISSING_DOCUMENT" ||
    res.code === "NOT_A_DIRECTORY" ||
    res.code === "PROVIDER_ERROR" ||
    res.code === "PICKER_ALREADY_ACTIVE" ||
    res.code === "NO_ACTIVITY_HANDLER"
      ? res.code
      : res.status === "permission_denied"
      ? "PERMISSION_DENIED"
      : "PROVIDER_ERROR";
  throw new NativeBridgeError(
    code,
    "electron.showOpenDialog",
    res.message || `Directory selection failed with status "${res.status}".`
  );
}

type SafFileOpsPlugin = Pick<
  ItchNativeBridgePlugin,
  | "listFiles"
  | "createFile"
  | "writeUtf8"
  | "readUtf8"
  | "copyFile"
  | "deleteFile"
  | "cancelSafOperation"
>;

function callSafMethod<T>(
  capability: string,
  method: ((...args: any[]) => Promise<T>) | undefined,
  invoke: (fn: (...args: any[]) => Promise<T>) => Promise<T>
): Promise<T> {
  if (typeof method !== "function") {
    return Promise.reject(
      new NativeBridgeError(
        "NOT_IMPLEMENTED",
        capability,
        `Native plugin method for "${capability}" is not available.`
      )
    );
  }
  return callNative(capability, () => invoke(method));
}

/**
 * Pure wrapper factory for Phase 3F.1 native SAF file-operation methods.
 * Exported for deterministic unit testing against the real forwarding logic.
 */
export function createSafFileOpsBridge(plugin: Partial<SafFileOpsPlugin>) {
  return {
    listFiles: (options: SafListFilesOptions): Promise<SafListFilesResult> =>
      callSafMethod("saf.listFiles", plugin.listFiles, (fn) =>
        fn.call(plugin, { treeUri: options.treeUri })
      ),

    createFile: (options: SafCreateFileOptions): Promise<SafCreateFileResult> => {
      const payload: SafCreateFileOptions = {
        treeUri: options.treeUri,
        name: options.name,
      };
      if (options.mimeType !== undefined) {
        payload.mimeType = options.mimeType;
      }
      return callSafMethod("saf.createFile", plugin.createFile, (fn) =>
        fn.call(plugin, payload)
      );
    },

    writeUtf8: (options: SafWriteUtf8Options): Promise<SafWriteFileResult> =>
      callSafMethod("saf.writeUtf8", plugin.writeUtf8, (fn) =>
        fn.call(plugin, {
          treeUri: options.treeUri,
          fileUri: options.fileUri,
          content: options.content,
        })
      ),

    readUtf8: (options: SafReadUtf8Options): Promise<SafReadFileResult> => {
      const payload: SafReadUtf8Options = {
        treeUri: options.treeUri,
        fileUri: options.fileUri,
      };
      if (options.maxBytes !== undefined) {
        payload.maxBytes = options.maxBytes;
      }
      if (options.operationId !== undefined) {
        payload.operationId = options.operationId;
      }
      return callSafMethod("saf.readUtf8", plugin.readUtf8, (fn) =>
        fn.call(plugin, payload)
      );
    },

    copyFile: (options: SafCopyFileOptions): Promise<SafCopyFileResult> => {
      const payload: SafCopyFileOptions = {
        treeUri: options.treeUri,
        sourceFileUri: options.sourceFileUri,
        destinationName: options.destinationName,
      };
      if (options.mimeType !== undefined) {
        payload.mimeType = options.mimeType;
      }
      if (options.bufferSize !== undefined) {
        payload.bufferSize = options.bufferSize;
      }
      if (options.expectedSha256 !== undefined) {
        payload.expectedSha256 = options.expectedSha256;
      }
      if (options.operationId !== undefined) {
        payload.operationId = options.operationId;
      }
      return callSafMethod("saf.copyFile", plugin.copyFile, (fn) =>
        fn.call(plugin, payload)
      );
    },

    deleteFile: (options: SafDeleteFileOptions): Promise<SafDeleteFileResult> =>
      callSafMethod("saf.deleteFile", plugin.deleteFile, (fn) =>
        fn.call(plugin, {
          treeUri: options.treeUri,
          fileUri: options.fileUri,
        })
      ),

    cancelSafOperation: (
      options: SafCancelOperationOptions
    ): Promise<SafCancelOperationResult> =>
      callSafMethod("saf.cancelOperation", plugin.cancelSafOperation, (fn) =>
        fn.call(plugin, { operationId: options.operationId })
      ),
  };
}

const safFileOpsNative = createSafFileOpsBridge(nativePlugin);

export function createSafValidateDirectory(
  plugin: Pick<ItchNativeBridgePlugin, "validateDirectory">
) {
  return (uri: string): Promise<SafValidationResult> => {
    if (typeof uri !== "string") {
      return Promise.reject(
        new NativeBridgeError(
          "INVALID_ARGUMENT",
          "saf.validateDirectory",
          "validateDirectory expects a string URI (validateDirectory(treeUri)), not an options object."
        )
      );
    }
    return callNative("saf.validateDirectory", () =>
      plugin.validateDirectory({ uri })
    );
  };
}

const safValidateDirectoryNative = createSafValidateDirectory(nativePlugin);

const VALID_OAUTH_PHASES = new Set<OAuthPhase>([
  "IDLE",
  "PENDING",
  "CALLBACK_RECEIVED",
  "VALIDATING",
  "EXCHANGING",
  "SUCCEEDED",
  "CANCELLED",
  "FAILED",
  "EXPIRED",
]);

function sanitizeSafeUser(raw: unknown): OAuthUser | null {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  const id = typeof obj.id === "number" && Number.isFinite(obj.id) ? obj.id : 0;
  const username =
    typeof obj.username === "string" ? obj.username.trim() : "";
  if (id <= 0 || !username) {
    return null;
  }
  const safeUrl = (v: unknown) =>
    typeof v === "string" &&
    (v.startsWith("https://") || v.startsWith("http://"))
      ? v
      : "";
  return {
    id,
    username,
    displayName: typeof obj.displayName === "string" ? obj.displayName : "",
    developer: Boolean(obj.developer),
    pressUser: Boolean(obj.pressUser),
    url: safeUrl(obj.url),
    coverUrl: safeUrl(obj.coverUrl),
    stillCoverUrl: safeUrl(obj.stillCoverUrl),
  };
}

function sanitizeSafeProfile(raw: unknown): OAuthProfile | null {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  const id = typeof obj.id === "number" && Number.isFinite(obj.id) ? obj.id : 0;
  const user = sanitizeSafeUser(obj.user);
  if (id <= 0 || !user) {
    return null;
  }
  return {
    id,
    lastConnected:
      typeof obj.lastConnected === "string" ? obj.lastConnected : "",
    user,
  };
}

/**
 * Strictly allowlists fields from native OAuth status payloads so no unexpected
 * secret field (`code`, `codeVerifier`, `state`, `authorizationUrl`, `cookie`)
 * can ever propagate into Redux state or UI components.
 */
export function sanitizeOAuthStatus(raw: unknown): OAuthStatus {
  const obj =
    raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  const rawPhase = typeof obj.phase === "string" ? obj.phase : "IDLE";
  const phase: OAuthPhase = VALID_OAUTH_PHASES.has(rawPhase as OAuthPhase)
    ? (rawPhase as OAuthPhase)
    : "FAILED";
  return {
    phase,
    sessionId: typeof obj.sessionId === "string" ? obj.sessionId : null,
    expiresAtMs:
      typeof obj.expiresAtMs === "number" && Number.isFinite(obj.expiresAtMs)
        ? obj.expiresAtMs
        : null,
    profile: sanitizeSafeProfile(obj.profile),
    errorCode: typeof obj.errorCode === "string" ? obj.errorCode : null,
    errorMessage:
      typeof obj.errorMessage === "string" ? obj.errorMessage : null,
    retryAllowed:
      typeof obj.retryAllowed === "boolean" ? obj.retryAllowed : true,
    liveEnabled: Boolean(obj.liveEnabled),
  };
}

export function sanitizeOAuthStartResponse(raw: unknown): OAuthStartResponse {
  const obj =
    raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  const rawPhase = typeof obj.phase === "string" ? obj.phase : "PENDING";
  const phase: OAuthPhase = VALID_OAUTH_PHASES.has(rawPhase as OAuthPhase)
    ? (rawPhase as OAuthPhase)
    : "PENDING";
  const sessionId = typeof obj.sessionId === "string" ? obj.sessionId : "";
  const expiresAtMs =
    typeof obj.expiresAtMs === "number" && Number.isFinite(obj.expiresAtMs)
      ? obj.expiresAtMs
      : 0;
  if (!sessionId || expiresAtMs <= 0) {
    throw new NativeBridgeError(
      "OAUTH_INVALID_RESPONSE",
      "oauth.startLogin",
      "Native OAuth start response was missing session metadata."
    );
  }
  return {
    phase,
    sessionId,
    expiresAtMs,
    liveEnabled: Boolean(obj.liveEnabled),
  };
}

type OAuthBridgePlugin = Pick<
  ItchNativeBridgePlugin,
  | "startOAuthLogin"
  | "cancelOAuthLogin"
  | "resetOAuthSession"
  | "getOAuthStatus"
  | "addListener"
>;

/**
 * Pure wrapper factory for Phase 3G.2 native OAuth bridge methods.
 * Intentionally excludes any JS callback-submission method so raw redirect URIs
 * stay exclusively inside Android native `handleOnNewIntent`.
 */
export function createOAuthBridge(plugin: Partial<OAuthBridgePlugin>) {
  return {
    startLogin: async (
      options?: OAuthStartOptions
    ): Promise<OAuthStartResponse> => {
      if (typeof plugin.startOAuthLogin !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "oauth.startLogin",
          'Native plugin method for "oauth.startLogin" is not available.'
        );
      }
      const payload: OAuthStartOptions = {};
      if (options?.forceReplace !== undefined) {
        payload.forceReplace = Boolean(options.forceReplace);
      }
      const raw = await callNative("oauth.startLogin", () =>
        plugin.startOAuthLogin!(payload)
      );
      return sanitizeOAuthStartResponse(raw);
    },

    cancelLogin: async (options?: OAuthCancelOptions): Promise<OAuthStatus> => {
      if (typeof plugin.cancelOAuthLogin !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "oauth.cancelLogin",
          'Native plugin method for "oauth.cancelLogin" is not available.'
        );
      }
      const payload: OAuthCancelOptions = {};
      if (typeof options?.sessionId === "string" && options.sessionId.trim()) {
        payload.sessionId = options.sessionId.trim();
      }
      const raw = await callNative("oauth.cancelLogin", () =>
        plugin.cancelOAuthLogin!(payload)
      );
      return sanitizeOAuthStatus(raw);
    },

    resetSession: async (): Promise<OAuthStatus> => {
      if (typeof plugin.resetOAuthSession !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "oauth.resetSession",
          'Native plugin method for "oauth.resetSession" is not available.'
        );
      }
      const raw = await callNative("oauth.resetSession", () =>
        plugin.resetOAuthSession!()
      );
      return sanitizeOAuthStatus(raw);
    },

    getStatus: async (): Promise<OAuthStatus> => {
      if (typeof plugin.getOAuthStatus !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "oauth.getStatus",
          'Native plugin method for "oauth.getStatus" is not available.'
        );
      }
      const raw = await callNative("oauth.getStatus", () =>
        plugin.getOAuthStatus!()
      );
      return sanitizeOAuthStatus(raw);
    },

    addStateListener: (
      listener: (status: OAuthStatus) => void
    ): Promise<PluginListenerHandle> => {
      if (typeof plugin.addListener !== "function") {
        return Promise.reject(
          new NativeBridgeError(
            "NOT_IMPLEMENTED",
            "oauth.stateListener",
            'Native plugin listener for "oauthStateChanged" is not available.'
          )
        );
      }
      return plugin.addListener("oauthStateChanged", (raw) => {
        listener(sanitizeOAuthStatus(raw));
      });
    },
  };
}

const oauthNative = createOAuthBridge(nativePlugin);

const VALID_DOWNLOAD_PHASES = new Set<DownloadPhase>([
  "preparing",
  "staging",
  "verifying",
  "exporting",
  "completed",
  "cancelled",
  "failed",
]);

/**
 * Strictly allowlists fields from native download snapshot payloads so no
 * unexpected field can propagate into Redux state or UI components.
 */
export function sanitizeAndroidDownloadSnapshot(
  raw: unknown
): AndroidDownloadSnapshot {
  const obj =
    raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  const rawPhase = typeof obj.phase === "string" ? obj.phase : "failed";
  const phase: DownloadPhase = VALID_DOWNLOAD_PHASES.has(
    rawPhase as DownloadPhase
  )
    ? (rawPhase as DownloadPhase)
    : "failed";
  const finiteOrZero = (v: unknown) =>
    typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : 0;
  return {
    downloadId: typeof obj.downloadId === "string" ? obj.downloadId : "",
    displayName: typeof obj.displayName === "string" ? obj.displayName : "",
    phase,
    bytesTransferred: finiteOrZero(obj.bytesTransferred),
    totalBytes: finiteOrZero(obj.totalBytes),
    progress: Math.min(1, finiteOrZero(obj.progress)),
    bps: finiteOrZero(obj.bps),
    sha256: typeof obj.sha256 === "string" ? obj.sha256 : null,
    destinationUri:
      typeof obj.destinationUri === "string" ? obj.destinationUri : null,
    partialCleanedUp:
      typeof obj.partialCleanedUp === "boolean" ? obj.partialCleanedUp : null,
    errorCode: typeof obj.errorCode === "string" ? obj.errorCode : null,
    errorMessage:
      typeof obj.errorMessage === "string" ? obj.errorMessage : null,
    updatedAtMs: finiteOrZero(obj.updatedAtMs),
    currentFile: typeof obj.currentFile === "string" ? obj.currentFile : null,
    filesCompleted: Math.floor(finiteOrZero(obj.filesCompleted)),
    totalFiles: Math.floor(finiteOrZero(obj.totalFiles)),
    failedCount: Math.floor(finiteOrZero(obj.failedCount)),
    folderName: typeof obj.folderName === "string" ? obj.folderName : null,
    treeUri: typeof obj.treeUri === "string" ? obj.treeUri : null,
    sourceSubdir:
      typeof obj.sourceSubdir === "string" ? obj.sourceSubdir : null,
  };
}

function sanitizeAndroidStorageInfo(raw: unknown): AndroidStorageInfo {
  const obj =
    raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  const finiteOrZero = (v: unknown) =>
    typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : 0;
  return {
    availableBytes: finiteOrZero(obj.availableBytes),
    totalBytes: finiteOrZero(obj.totalBytes),
    stagingPath: typeof obj.stagingPath === "string" ? obj.stagingPath : "",
    installsPath: typeof obj.installsPath === "string" ? obj.installsPath : "",
  };
}

function sanitizeAndroidInstalledFile(raw: unknown): AndroidInstalledFile | null {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  const relativePath =
    typeof obj.relativePath === "string" ? obj.relativePath.trim() : "";
  if (!relativePath) {
    return null;
  }
  const sizeBytes =
    typeof obj.sizeBytes === "number" &&
    Number.isFinite(obj.sizeBytes) &&
    obj.sizeBytes >= 0
      ? obj.sizeBytes
      : 0;
  return { relativePath, sizeBytes };
}

type DownloadsBridgePlugin = Pick<
  ItchNativeBridgePlugin,
  | "downloadExportToSaf"
  | "downloadExportDirectoryToSaf"
  | "downloadListInstalledFiles"
  | "downloadCancel"
  | "downloadList"
  | "downloadClearFinished"
  | "downloadStorageInfo"
  | "addListener"
>;

/**
 * Pure wrapper factory for Phase 3H native two-stage Android downloads.
 * Exported for deterministic unit testing against the real forwarding logic.
 */
export function createDownloadsBridge(plugin: Partial<DownloadsBridgePlugin>) {
  return {
    exportToSaf: async (
      options: DownloadExportToSafOptions
    ): Promise<AndroidDownloadSnapshot> => {
      if (typeof plugin.downloadExportToSaf !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.exportToSaf",
          'Native plugin method for "downloads.exportToSaf" is not available.'
        );
      }
      const payload: DownloadExportToSafOptions = {
        downloadId: options.downloadId,
        stagedRelativePath: options.stagedRelativePath,
        treeUri: options.treeUri,
        destinationName: options.destinationName,
      };
      if (options.mimeType !== undefined) {
        payload.mimeType = options.mimeType;
      }
      if (options.expectedSha256 !== undefined) {
        payload.expectedSha256 = options.expectedSha256;
      }
      if (options.deleteStagedOnSuccess !== undefined) {
        payload.deleteStagedOnSuccess = Boolean(options.deleteStagedOnSuccess);
      }
      if (options.sourceKind !== undefined) {
        payload.sourceKind = options.sourceKind;
      }
      const raw = await callNative("downloads.exportToSaf", () =>
        plugin.downloadExportToSaf!(payload)
      );
      return sanitizeAndroidDownloadSnapshot(raw);
    },

    exportDirectoryToSaf: async (
      options: DownloadExportDirectoryToSafOptions
    ): Promise<AndroidDownloadSnapshot> => {
      if (typeof plugin.downloadExportDirectoryToSaf !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.exportDirectoryToSaf",
          'Native plugin method for "downloads.exportDirectoryToSaf" is not available.'
        );
      }
      const payload: DownloadExportDirectoryToSafOptions = {
        downloadId: options.downloadId,
        sourceSubdir: options.sourceSubdir,
        treeUri: options.treeUri,
        folderName: options.folderName,
      };
      if (options.duplicatePolicy !== undefined) {
        payload.duplicatePolicy = options.duplicatePolicy;
      }
      if (options.sourceKind !== undefined) {
        payload.sourceKind = options.sourceKind;
      }
      const raw = await callNative("downloads.exportDirectoryToSaf", () =>
        plugin.downloadExportDirectoryToSaf!(payload)
      );
      return sanitizeAndroidDownloadSnapshot(raw);
    },

    listInstalledFiles: async (
      relativeSubdir?: string
    ): Promise<AndroidListInstalledFilesResult> => {
      if (typeof plugin.downloadListInstalledFiles !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.listInstalledFiles",
          'Native plugin method for "downloads.listInstalledFiles" is not available.'
        );
      }
      const raw = await callNative("downloads.listInstalledFiles", () =>
        plugin.downloadListInstalledFiles!(
          relativeSubdir !== undefined ? { relativeSubdir } : undefined
        )
      );
      const rawFiles = Array.isArray(raw?.files) ? raw.files : [];
      const files: AndroidInstalledFile[] = [];
      for (const entry of rawFiles) {
        const clean = sanitizeAndroidInstalledFile(entry);
        if (clean) {
          files.push(clean);
        }
      }
      return {
        ok: Boolean(raw?.ok),
        files,
        errorCode: typeof raw?.errorCode === "string" ? raw.errorCode : null,
        errorMessage:
          typeof raw?.errorMessage === "string" ? raw.errorMessage : null,
      };
    },

    cancel: async (
      downloadId: string
    ): Promise<{ cancelled: boolean; downloadId: string }> => {
      if (typeof plugin.downloadCancel !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.cancel",
          'Native plugin method for "downloads.cancel" is not available.'
        );
      }
      return callNative("downloads.cancel", () =>
        plugin.downloadCancel!({ downloadId })
      );
    },

    list: async (): Promise<AndroidDownloadSnapshot[]> => {
      if (typeof plugin.downloadList !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.list",
          'Native plugin method for "downloads.list" is not available.'
        );
      }
      const raw = await callNative("downloads.list", () =>
        plugin.downloadList!()
      );
      const list = Array.isArray(raw?.downloads) ? raw.downloads : [];
      return list.map(sanitizeAndroidDownloadSnapshot);
    },

    clearFinished: async (): Promise<{ removedCount: number }> => {
      if (typeof plugin.downloadClearFinished !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.clearFinished",
          'Native plugin method for "downloads.clearFinished" is not available.'
        );
      }
      return callNative("downloads.clearFinished", () =>
        plugin.downloadClearFinished!()
      );
    },

    storageInfo: async (): Promise<AndroidStorageInfo> => {
      if (typeof plugin.downloadStorageInfo !== "function") {
        throw new NativeBridgeError(
          "NOT_IMPLEMENTED",
          "downloads.storageInfo",
          'Native plugin method for "downloads.storageInfo" is not available.'
        );
      }
      const raw = await callNative("downloads.storageInfo", () =>
        plugin.downloadStorageInfo!()
      );
      return sanitizeAndroidStorageInfo(raw);
    },

    addProgressListener: (
      listener: (snapshot: AndroidDownloadSnapshot) => void
    ): Promise<PluginListenerHandle> => {
      if (typeof plugin.addListener !== "function") {
        return Promise.reject(
          new NativeBridgeError(
            "NOT_IMPLEMENTED",
            "downloads.progressListener",
            'Native plugin listener for "downloadProgress" is not available.'
          )
        );
      }
      return plugin.addListener("downloadProgress", (raw) => {
        listener(sanitizeAndroidDownloadSnapshot(raw));
      });
    },
  };
}

const downloadsNative = createDownloadsBridge(nativePlugin);

export const androidBridge = {
  getCapabilities: () =>
    callNative("bridge.getCapabilities", () => nativePlugin.getCapabilities()),

  getPlatformInfo: () =>
    callNative("platform.getInfo", () => nativePlugin.getPlatformInfo()),

  sysinfoReport: () =>
    callNative("sysinfo.report", () => nativePlugin.sysinfoReport()),

  getUserCacheSize: async (): Promise<number> => {
    const res = await callNative("electron.getUserCacheSize", () =>
      nativePlugin.getUserCacheSize()
    );
    return res.bytes;
  },

  openExternalUrl: (url: string) =>
    callNative("actions.openInExternalBrowser", () =>
      nativePlugin.openExternalUrl({ url })
    ),

  openInAppBrowser: async (
    options?: OpenInAppBrowserOptions
  ): Promise<InAppBrowserResult> => {
    const raw = await callNative("browser.openInApp", () =>
      nativePlugin.openInAppBrowser(
        options?.url ? { url: options.url } : {}
      )
    );
    return {
      closed: Boolean(raw?.closed),
      selectedGameUrl:
        typeof raw?.selectedGameUrl === "string" && raw.selectedGameUrl.trim()
          ? raw.selectedGameUrl.trim()
          : null,
      openInstallHint: Boolean(raw?.openInstallHint),
    };
  },

  embeddedBrowserShow: (options: EmbeddedBrowserShowOptions) =>
    callNative("browser.embedded.show", () =>
      nativePlugin.embeddedBrowserShow({
        tabId: options.tabId,
        url: options.url,
        x: options.x,
        y: options.y,
        width: options.width,
        height: options.height,
        scale: options.scale,
      })
    ),

  embeddedBrowserUpdateBounds: (options: EmbeddedBrowserBounds) =>
    callNative("browser.embedded.bounds", () =>
      nativePlugin.embeddedBrowserUpdateBounds({
        tabId: options.tabId,
        x: options.x,
        y: options.y,
        width: options.width,
        height: options.height,
        scale: options.scale,
      })
    ),

  embeddedBrowserHide: (tabId?: string) =>
    callNative("browser.embedded.hide", () =>
      nativePlugin.embeddedBrowserHide(tabId ? { tabId } : undefined)
    ),

  embeddedBrowserLoadUrl: (url: string, tabId?: string) =>
    callNative("browser.embedded.loadUrl", () =>
      nativePlugin.embeddedBrowserLoadUrl(tabId ? { tabId, url } : { url })
    ),

  embeddedBrowserGoBack: (tabId?: string) =>
    callNative("browser.embedded.goBack", () =>
      nativePlugin.embeddedBrowserGoBack(tabId ? { tabId } : undefined)
    ),

  embeddedBrowserGoForward: (tabId?: string) =>
    callNative("browser.embedded.goForward", () =>
      nativePlugin.embeddedBrowserGoForward(tabId ? { tabId } : undefined)
    ),

  embeddedBrowserReload: (tabId?: string) =>
    callNative("browser.embedded.reload", () =>
      nativePlugin.embeddedBrowserReload(tabId ? { tabId } : undefined)
    ),

  embeddedBrowserStop: (tabId?: string) =>
    callNative("browser.embedded.stop", () =>
      nativePlugin.embeddedBrowserStop(tabId ? { tabId } : undefined)
    ),

  embeddedBrowserDestroy: (tabId?: string) =>
    callNative("browser.embedded.destroy", () =>
      nativePlugin.embeddedBrowserDestroy(tabId ? { tabId } : undefined)
    ),

  addEmbeddedBrowserStateListener: (
    listener: (state: EmbeddedBrowserState) => void
  ): Promise<PluginListenerHandle> =>
    nativePlugin.addListener("embeddedBrowserState", (raw) => {
      const obj =
        raw && typeof raw === "object"
          ? (raw as unknown as Record<string, unknown>)
          : {};
      const gameId =
        typeof obj.gameId === "number" &&
        Number.isInteger(obj.gameId) &&
        obj.gameId > 0
          ? obj.gameId
          : null;
      listener({
        tabId:
          typeof obj.tabId === "string" && obj.tabId.trim()
            ? obj.tabId.trim()
            : "default",
        url: typeof obj.url === "string" ? obj.url : "",
        title: typeof obj.title === "string" ? obj.title : "",
        loading: Boolean(obj.loading),
        canGoBack: Boolean(obj.canGoBack),
        canGoForward: Boolean(obj.canGoForward),
        error: typeof obj.error === "string" ? obj.error : null,
        gameId,
        gameUrl: typeof obj.gameUrl === "string" ? obj.gameUrl : null,
        visible: Boolean(obj.visible),
      });
    }),

  readAppLog: async (): Promise<string> => {
    const res = await callNative("files.readAppLog", () =>
      nativePlugin.readAppLog()
    );
    return res.content;
  },

  showOpenDialog: async (): Promise<string[]> => {
    const res = await callNative("electron.showOpenDialog", () =>
      nativePlugin.showOpenDialog()
    );
    return mapSelectResultToFilePaths(res);
  },

  selectDirectory: (): Promise<SafSelectDirectoryResult> =>
    callNative("saf.selectDirectory", () => nativePlugin.selectDirectory()),

  getSelectedDirectories: async (): Promise<SafDirectoryInfo[]> => {
    const res = await callNative("saf.getSelectedDirectories", () =>
      nativePlugin.getSelectedDirectories()
    );
    return res.directories;
  },

  validateDirectory: safValidateDirectoryNative,

  releaseDirectoryPermission: (uri: string): Promise<SafReleaseResult> =>
    callNative("saf.releaseDirectoryPermission", () =>
      nativePlugin.releaseDirectoryPermission({ uri })
    ),

  listFiles: safFileOpsNative.listFiles,
  createFile: safFileOpsNative.createFile,
  writeUtf8: safFileOpsNative.writeUtf8,
  readUtf8: safFileOpsNative.readUtf8,
  copyFile: safFileOpsNative.copyFile,
  deleteFile: safFileOpsNative.deleteFile,
  cancelSafOperation: safFileOpsNative.cancelSafOperation,

  pathKind: async (path: string): Promise<PathKind> => {
    const res = await callNative("files.pathKind", () =>
      nativePlugin.pathKind({ path })
    );
    return res.kind;
  },

  butlerStart: () =>
    callNative("butler.start", () => nativePlugin.butlerStart()),

  butlerStop: () =>
    callNative("butler.stop", () => nativePlugin.butlerStop()),

  butlerRestart: () =>
    callNative("butler.restart", () => nativePlugin.butlerRestart()),

  butlerStatus: () =>
    callNative("butler.status", () => nativePlugin.butlerStatus()),

  butlerHealthCheck: (timeoutMs?: number) =>
    callNative("butler.healthCheck", () =>
      nativePlugin.butlerHealthCheck(
        timeoutMs !== undefined ? { timeoutMs } : undefined
      )
    ),

  butlerCancel: (requestId: string) =>
    callNative("butler.cancel", () =>
      nativePlugin.butlerCancel({ requestId })
    ),

  butlerCancelAll: (reason?: string) =>
    callNative("butler.cancelAll", () =>
      nativePlugin.butlerCancelAll(reason !== undefined ? { reason } : undefined)
    ),

  exportDownloadToSaf: downloadsNative.exportToSaf,
  exportDirectoryToSaf: downloadsNative.exportDirectoryToSaf,
  listInstalledAndroidFiles: downloadsNative.listInstalledFiles,
  cancelAndroidDownload: downloadsNative.cancel,
  listAndroidDownloads: downloadsNative.list,
  clearFinishedAndroidDownloads: downloadsNative.clearFinished,
  getDownloadStorageInfo: downloadsNative.storageInfo,
  addDownloadProgressListener: downloadsNative.addProgressListener,

  butlerdCall: async <T = any>(
    method: string,
    params?: Record<string, unknown>,
    options?: ButlerCallOptions
  ): Promise<T> => {
    const res = await callNative(
      `butlerd.${method}`,
      () =>
        nativePlugin.butlerdCall<T>({
          method,
          params: params ?? {},
          requestId: options?.requestId,
          timeoutMs: options?.timeoutMs,
        }),
      method
    );
    return res.result;
  },

  addButlerNotificationListener: (
    listener: (event: ButlerNotificationEvent) => void
  ): Promise<PluginListenerHandle> =>
    nativePlugin.addListener("butlerNotification", listener),

  addButlerStateListener: (
    listener: (status: ButlerStatus) => void
  ): Promise<PluginListenerHandle> =>
    nativePlugin.addListener("butlerStateChanged", listener),

  safListExportedFiles: (
    treeUri: string,
    folderName: string
  ): Promise<SafExportedFilesResult> =>
    callNative("saf.listExportedFiles", () =>
      nativePlugin.safListExportedFiles({ treeUri, folderName })
    ),

  safDeleteExportedDirectory: (
    treeUri: string,
    folderName: string
  ): Promise<SafDeleteDirectoryResult> =>
    callNative("saf.deleteExportedDirectory", () =>
      nativePlugin.safDeleteExportedDirectory({ treeUri, folderName })
    ),

  launchHtmlGame: (options: LaunchHtmlGameOptions): Promise<LaunchHtmlGameResult> =>
    callNative("htmlGame.launch", () =>
      nativePlugin.launchHtmlGame({
        gameId: options.gameId,
        title: options.title,
        relativeSubdir: options.relativeSubdir,
        safTreeUri: options.safTreeUri,
        safFolderName: options.safFolderName,
        entryPath: options.entryPath,
      })
    ),

  startOAuthLogin: oauthNative.startLogin,
  cancelOAuthLogin: oauthNative.cancelLogin,
  resetOAuthSession: oauthNative.resetSession,
  getOAuthStatus: oauthNative.getStatus,
  addOAuthStateListener: oauthNative.addStateListener,

  getGPUFeatureStatus: (): Promise<never> =>
    callNative("electron.getGPUFeatureStatus", () =>
      nativePlugin.getGPUFeatureStatus()
    ),
};
