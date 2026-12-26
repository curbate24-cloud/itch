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

export interface NativeCapabilitiesMap {
  getPlatformInfo: NativeCapabilityStatus;
  sysinfoReport: NativeCapabilityStatus;
  getUserCacheSize: NativeCapabilityStatus;
  openExternalUrl: NativeCapabilityStatus;
  readAppLog: NativeCapabilityStatus;
  showOpenDialog: NativeCapabilityStatus;
  pathKind: NativeCapabilityStatus;
  butlerdCall: NativeCapabilityStatus;
  butlerLifecycle: NativeCapabilityStatus;
  safDirectory: NativeCapabilityStatus;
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
  readAppLog(): Promise<{ content: string }>;
  showOpenDialog(): Promise<SafSelectDirectoryResult>;
  selectDirectory(): Promise<SafSelectDirectoryResult>;
  getSelectedDirectories(): Promise<{ directories: SafDirectoryInfo[] }>;
  validateDirectory(options: { uri: string }): Promise<SafValidationResult>;
  releaseDirectoryPermission(options: {
    uri: string;
  }): Promise<SafReleaseResult>;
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
  butlerdCall<T = unknown>(options: {
    method: string;
    params?: Record<string, unknown>;
    requestId?: string;
    timeoutMs?: number;
  }): Promise<ButlerRpcResponse<T>>;
  addListener(
    eventName: "butlerNotification",
    listenerFunc: (event: ButlerNotificationEvent) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "butlerStateChanged",
    listenerFunc: (status: ButlerStatus) => void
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

  validateDirectory: (uri: string): Promise<SafValidationResult> =>
    callNative("saf.validateDirectory", () =>
      nativePlugin.validateDirectory({ uri })
    ),

  releaseDirectoryPermission: (uri: string): Promise<SafReleaseResult> =>
    callNative("saf.releaseDirectoryPermission", () =>
      nativePlugin.releaseDirectoryPermission({ uri })
    ),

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

  getGPUFeatureStatus: (): Promise<never> =>
    callNative("electron.getGPUFeatureStatus", () =>
      nativePlugin.getGPUFeatureStatus()
    ),
};
