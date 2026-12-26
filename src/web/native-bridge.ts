import {
  Capacitor,
  PluginListenerHandle,
  registerPlugin,
} from "@capacitor/core";
import type { PathKind, SysinfoReport } from "common/ipc-types";
import { deserializeNativeError } from "web/errors";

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
  showOpenDialog(): Promise<{ filePaths: string[] }>;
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
    return res.filePaths;
  },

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
