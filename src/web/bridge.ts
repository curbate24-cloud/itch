import { createRequest } from "@itchio/butlerd/lib/support";
import type { Message } from "common/helpers/bridge";
import type { PathKind, SysinfoReport } from "common/ipc-types";
import type { Logger } from "common/logger";
import type { Store } from "common/types";
import {
  ButlerUnavailableError,
  NativeBridgeError,
  UnsupportedInBrowserError,
} from "./errors";
import {
  androidBridge,
  isAndroidNative,
  type AndroidDownloadSnapshot,
  type AndroidInstalledFile,
  type AndroidListInstalledFilesResult,
  type AndroidStorageInfo,
  type DownloadExportDirectoryToSafOptions,
  type DownloadExportToSafOptions,
  type DownloadPhase,
  type EmbeddedBrowserBounds,
  type EmbeddedBrowserShowOptions,
  type EmbeddedBrowserState,
  type InAppBrowserResult,
  type LaunchHtmlGameOptions,
  type LaunchHtmlGameResult,
  type OpenInAppBrowserOptions,
  type SafDuplicatePolicy,
  type OAuthCancelOptions,
  type OAuthPhase,
  type OAuthProfile,
  type OAuthStartOptions,
  type OAuthStartResponse,
  type OAuthStatus,
  type OAuthUser,
  type SafCancelOperationOptions,
  type SafCancelOperationResult,
  type SafCopyFileOptions,
  type SafCopyFileResult,
  type SafCopyStatus,
  type SafCreateFileOptions,
  type SafCreateFileResult,
  type SafDeleteDirectoryResult,
  type SafDeleteFileOptions,
  type SafDeleteFileResult,
  type SafDirectoryInfo,
  type SafExportedFilesResult,
  type SafFileEntry,
  type SafFileErrorCode,
  type SafListFilesOptions,
  type SafListFilesResult,
  type SafReadFileResult,
  type SafReadUtf8Options,
  type SafReleaseResult,
  type SafSelectDirectoryResult,
  type SafValidationResult,
  type SafWriteFileResult,
  type SafWriteUtf8Options,
} from "./native-bridge";

import * as nodeUrl from "./node-shims/url";
import * as qs from "./node-shims/querystring";

export type {
  AndroidDownloadSnapshot,
  AndroidInstalledFile,
  AndroidListInstalledFilesResult,
  AndroidStorageInfo,
  DownloadExportDirectoryToSafOptions,
  DownloadExportToSafOptions,
  DownloadPhase,
  EmbeddedBrowserBounds,
  EmbeddedBrowserShowOptions,
  EmbeddedBrowserState,
  InAppBrowserResult,
  LaunchHtmlGameOptions,
  LaunchHtmlGameResult,
  OpenInAppBrowserOptions,
  SafDuplicatePolicy,
  OAuthCancelOptions,
  OAuthPhase,
  OAuthProfile,
  OAuthStartOptions,
  OAuthStartResponse,
  OAuthStatus,
  OAuthUser,
  SafCancelOperationOptions,
  SafCancelOperationResult,
  SafCopyFileOptions,
  SafCopyFileResult,
  SafCopyStatus,
  SafCreateFileOptions,
  SafCreateFileResult,
  SafDeleteFileOptions,
  SafDeleteFileResult,
  SafDirectoryInfo,
  SafFileEntry,
  SafFileErrorCode,
  SafListFilesOptions,
  SafListFilesResult,
  SafReadFileResult,
  SafReadUtf8Options,
  SafReleaseResult,
  SafSelectDirectoryResult,
  SafValidationResult,
  SafWriteFileResult,
  SafWriteUtf8Options,
};

declare const __APP_VERSION__: string;

const browserApp = {
  getName: () => "itch",
  isPackaged: process.env.NODE_ENV === "production",
};

const appVersion =
  typeof __APP_VERSION__ === "string" ? __APP_VERSION__ : "0.0.0";

export const url = {
  parse: nodeUrl.parse,
  format: nodeUrl.format,
};

export const querystring = {
  parse: qs.parse,
  stringify: qs.stringify,
};

export const github = {
  fetchReleases: async (releaseUrl: string): Promise<any> => {
    if (!releaseUrl.startsWith("https://api.github.com/")) {
      throw new Error("Only GitHub API URLs are allowed");
    }
    const response = await fetch(releaseUrl);
    if (!response.ok) {
      throw new Error(`HTTP ${response.status}: ${response.statusText}`);
    }
    return response.json();
  },
};

export const electron = {
  getApp: () => browserApp,
  showOpenDialog: async (_options: unknown): Promise<string[]> => {
    if (isAndroidNative()) {
      return androidBridge.showOpenDialog();
    }
    throw new UnsupportedInBrowserError(
      "electron.showOpenDialog",
      "requires native Android SAF / desktop file dialog bridge"
    );
  },
  getPathForFile: (_file: File): string => {
    if (isAndroidNative()) {
      throw new NativeBridgeError(
        "UNSUPPORTED_ON_PLATFORM",
        "electron.getPathForFile",
        "Android WebView does not expose arbitrary filesystem paths for dropped files."
      );
    }
    throw new UnsupportedInBrowserError(
      "electron.getPathForFile",
      "browsers do not expose arbitrary filesystem paths for dropped files"
    );
  },
  getUserCacheSize: async (_userId: number): Promise<number> => {
    if (isAndroidNative()) {
      return androidBridge.getUserCacheSize();
    }
    throw new UnsupportedInBrowserError(
      "electron.getUserCacheSize",
      "requires native WebView cache inspection"
    );
  },
  getGPUFeatureStatus: async (): Promise<Record<string, unknown>> => {
    if (isAndroidNative()) {
      return androidBridge.getGPUFeatureStatus();
    }
    throw new UnsupportedInBrowserError(
      "electron.getGPUFeatureStatus",
      "Electron GPU feature probing is not available in browsers"
    );
  },
};

export const useragent = {
  userAgent: (): string => {
    const base =
      typeof navigator !== "undefined" ? navigator.userAgent : "Mozilla/5.0";
    return `${base} itch/${appVersion}`;
  },
};

export const resources = {
  getImageURL: (imagePath: string): string => {
    const normalized = imagePath.replace(/^\/+/, "");
    return `/static/images/${normalized}`;
  },
};

export const paths = {
  legacyMarketPath: (): string => {
    if (isAndroidNative()) {
      throw new NativeBridgeError(
        "UNSUPPORTED_ON_PLATFORM",
        "paths.legacyMarketPath",
        "No desktop legacy market database exists on Android."
      );
    }
    throw new UnsupportedInBrowserError(
      "paths.legacyMarketPath",
      "no desktop legacy market database exists on web/Android"
    );
  },
};

export const files = {
  readAppLog: async (): Promise<string> => {
    if (isAndroidNative()) {
      return androidBridge.readAppLog();
    }
    throw new UnsupportedInBrowserError(
      "files.readAppLog",
      "requires native Android log file bridge"
    );
  },
  pathKind: async (path: string): Promise<PathKind> => {
    if (isAndroidNative()) {
      return androidBridge.pathKind(path);
    }
    throw new UnsupportedInBrowserError(
      "files.pathKind",
      "requires native filesystem bridge"
    );
  },
};

export const sysinfo = {
  report: async (): Promise<SysinfoReport> => {
    if (isAndroidNative()) {
      return androidBridge.sysinfoReport();
    }
    throw new UnsupportedInBrowserError(
      "sysinfo.report",
      "requires native device telemetry bridge (Build/EGL)"
    );
  },
};

export const butlerd = {
  rcall: async (
    _s: Store,
    logger: Logger,
    requestMessage: string,
    params: any,
    messages?: Message[]
  ): Promise<any> => {
    if (isAndroidNative()) {
      const notificationHandlers = (messages ?? []).filter(
        (m): m is Extract<Message, { type: "ON_NOTIFICATION" }> =>
          m.type === "ON_NOTIFICATION"
      );
      const logHook = (messages ?? []).find(
        (m): m is Extract<Message, { type: "HOOK_LOGGING" }> =>
          m.type === "HOOK_LOGGING"
      );
      const hasReverseRequests = (messages ?? []).some(
        (m) => m.type === "ON_REQUEST"
      );
      if (hasReverseRequests) {
        logger.warn(
          `Reverse requests registered for "${requestMessage}" are not supported on Android yet.`
        );
      }

      let listenerHandle: { remove: () => Promise<void> } | null = null;
      if (notificationHandlers.length > 0 || logHook) {
        listenerHandle = await androidBridge.addButlerNotificationListener(
          (event) => {
            if (logHook && event.method === "Log") {
              const logParams = event.params as {
                level?: string;
                message?: string;
              };
              const msg = logParams?.message ?? "";
              if (logParams?.level === "error") {
                logHook.logger.error(msg);
              } else if (logParams?.level === "warning") {
                logHook.logger.warn(msg);
              } else {
                logHook.logger.info(msg);
              }
            }
            for (const handler of notificationHandlers) {
              if (handler.messageName === event.method) {
                try {
                  handler.callback(event.params);
                } catch (err) {
                  logger.warn(
                    `Notification callback failed for "${event.method}": ${err}`
                  );
                }
              }
            }
          }
        );
      }

      try {
        const safeParams =
          params && typeof params === "object" && !Array.isArray(params)
            ? (params as Record<string, unknown>)
            : {};
        return await androidBridge.butlerdCall(requestMessage, safeParams);
      } finally {
        if (listenerHandle) {
          listenerHandle.remove().catch(() => {});
        }
      }
    }
    throw new ButlerUnavailableError(requestMessage);
  },
  createRequest,
};

export const saf = {
  selectDirectory: async (): Promise<SafSelectDirectoryResult> => {
    if (isAndroidNative()) {
      return androidBridge.selectDirectory();
    }
    throw new UnsupportedInBrowserError(
      "saf.selectDirectory",
      "requires native Android Storage Access Framework directory picker"
    );
  },

  getSelectedDirectories: async (): Promise<SafDirectoryInfo[]> => {
    if (isAndroidNative()) {
      return androidBridge.getSelectedDirectories();
    }
    throw new UnsupportedInBrowserError(
      "saf.getSelectedDirectories",
      "requires native Android Storage Access Framework persisted permissions"
    );
  },

  validateDirectory: async (uri: string): Promise<SafValidationResult> => {
    if (isAndroidNative()) {
      return androidBridge.validateDirectory(uri);
    }
    throw new UnsupportedInBrowserError(
      "saf.validateDirectory",
      "requires native Android Storage Access Framework access validation"
    );
  },

  releaseDirectoryPermission: async (
    uri: string
  ): Promise<SafReleaseResult> => {
    if (isAndroidNative()) {
      return androidBridge.releaseDirectoryPermission(uri);
    }
    throw new UnsupportedInBrowserError(
      "saf.releaseDirectoryPermission",
      "requires native Android Storage Access Framework permission management"
    );
  },

  listFiles: async (
    options: SafListFilesOptions
  ): Promise<SafListFilesResult> => {
    if (isAndroidNative()) {
      return androidBridge.listFiles(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.listFiles",
      "requires native Android Storage Access Framework file operations"
    );
  },

  createFile: async (
    options: SafCreateFileOptions
  ): Promise<SafCreateFileResult> => {
    if (isAndroidNative()) {
      return androidBridge.createFile(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.createFile",
      "requires native Android Storage Access Framework file operations"
    );
  },

  writeUtf8: async (
    options: SafWriteUtf8Options
  ): Promise<SafWriteFileResult> => {
    if (isAndroidNative()) {
      return androidBridge.writeUtf8(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.writeUtf8",
      "requires native Android Storage Access Framework file operations"
    );
  },

  readUtf8: async (
    options: SafReadUtf8Options
  ): Promise<SafReadFileResult> => {
    if (isAndroidNative()) {
      return androidBridge.readUtf8(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.readUtf8",
      "requires native Android Storage Access Framework file operations"
    );
  },

  copyFile: async (
    options: SafCopyFileOptions
  ): Promise<SafCopyFileResult> => {
    if (isAndroidNative()) {
      return androidBridge.copyFile(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.copyFile",
      "requires native Android Storage Access Framework file operations"
    );
  },

  deleteFile: async (
    options: SafDeleteFileOptions
  ): Promise<SafDeleteFileResult> => {
    if (isAndroidNative()) {
      return androidBridge.deleteFile(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.deleteFile",
      "requires native Android Storage Access Framework file operations"
    );
  },

  listExportedFiles: async (
    treeUri: string,
    folderName: string
  ): Promise<SafExportedFilesResult> => {
    if (isAndroidNative()) {
      return androidBridge.safListExportedFiles(treeUri, folderName);
    }
    throw new UnsupportedInBrowserError(
      "saf.listExportedFiles",
      "requires native Android Storage Access Framework file operations"
    );
  },

  deleteExportedDirectory: async (
    treeUri: string,
    folderName: string
  ): Promise<SafDeleteDirectoryResult> => {
    if (isAndroidNative()) {
      return androidBridge.safDeleteExportedDirectory(treeUri, folderName);
    }
    throw new UnsupportedInBrowserError(
      "saf.deleteExportedDirectory",
      "requires native Android Storage Access Framework file operations"
    );
  },

  cancelSafOperation: async (
    options: SafCancelOperationOptions
  ): Promise<SafCancelOperationResult> => {
    if (isAndroidNative()) {
      return androidBridge.cancelSafOperation(options);
    }
    throw new UnsupportedInBrowserError(
      "saf.cancelOperation",
      "requires native Android Storage Access Framework file operations"
    );
  },
};

export const oauth = {
  startLogin: async (
    options?: OAuthStartOptions
  ): Promise<OAuthStartResponse> => {
    if (isAndroidNative()) {
      return androidBridge.startOAuthLogin(options);
    }
    throw new UnsupportedInBrowserError(
      "oauth.startLogin",
      "requires native Android OAuth PKCE session bridge"
    );
  },

  cancelLogin: async (options?: OAuthCancelOptions): Promise<OAuthStatus> => {
    if (isAndroidNative()) {
      return androidBridge.cancelOAuthLogin(options);
    }
    throw new UnsupportedInBrowserError(
      "oauth.cancelLogin",
      "requires native Android OAuth PKCE session bridge"
    );
  },

  resetSession: async (): Promise<OAuthStatus> => {
    if (isAndroidNative()) {
      return androidBridge.resetOAuthSession();
    }
    throw new UnsupportedInBrowserError(
      "oauth.resetSession",
      "requires native Android OAuth PKCE session bridge"
    );
  },

  getStatus: async (): Promise<OAuthStatus> => {
    if (isAndroidNative()) {
      return androidBridge.getOAuthStatus();
    }
    throw new UnsupportedInBrowserError(
      "oauth.getStatus",
      "requires native Android OAuth PKCE session bridge"
    );
  },

  addStateListener: (listener: (status: OAuthStatus) => void) => {
    if (isAndroidNative()) {
      return androidBridge.addOAuthStateListener(listener);
    }
    return Promise.reject(
      new UnsupportedInBrowserError(
        "oauth.stateListener",
        "requires native Android OAuth PKCE session bridge"
      )
    );
  },
};

export const downloads = {
  exportToSaf: async (
    options: DownloadExportToSafOptions
  ): Promise<AndroidDownloadSnapshot> => {
    if (isAndroidNative()) {
      return androidBridge.exportDownloadToSaf(options);
    }
    throw new UnsupportedInBrowserError(
      "downloads.exportToSaf",
      "requires native Android staging-to-SAF download bridge"
    );
  },

  exportDirectoryToSaf: async (
    options: DownloadExportDirectoryToSafOptions
  ): Promise<AndroidDownloadSnapshot> => {
    if (isAndroidNative()) {
      return androidBridge.exportDirectoryToSaf(options);
    }
    throw new UnsupportedInBrowserError(
      "downloads.exportDirectoryToSaf",
      "requires native Android full-directory SAF export bridge"
    );
  },

  listInstalledFiles: async (
    relativeSubdir?: string
  ): Promise<AndroidListInstalledFilesResult> => {
    if (isAndroidNative()) {
      return androidBridge.listInstalledAndroidFiles(relativeSubdir);
    }
    throw new UnsupportedInBrowserError(
      "downloads.listInstalledFiles",
      "requires native Android app-private installs bridge"
    );
  },

  cancel: async (
    downloadId: string
  ): Promise<{ cancelled: boolean; downloadId: string }> => {
    if (isAndroidNative()) {
      return androidBridge.cancelAndroidDownload(downloadId);
    }
    throw new UnsupportedInBrowserError(
      "downloads.cancel",
      "requires native Android staging-to-SAF download bridge"
    );
  },

  list: async (): Promise<AndroidDownloadSnapshot[]> => {
    if (isAndroidNative()) {
      return androidBridge.listAndroidDownloads();
    }
    throw new UnsupportedInBrowserError(
      "downloads.list",
      "requires native Android staging-to-SAF download bridge"
    );
  },

  clearFinished: async (): Promise<{ removedCount: number }> => {
    if (isAndroidNative()) {
      return androidBridge.clearFinishedAndroidDownloads();
    }
    throw new UnsupportedInBrowserError(
      "downloads.clearFinished",
      "requires native Android staging-to-SAF download bridge"
    );
  },

  storageInfo: async (): Promise<AndroidStorageInfo> => {
    if (isAndroidNative()) {
      return androidBridge.getDownloadStorageInfo();
    }
    throw new UnsupportedInBrowserError(
      "downloads.storageInfo",
      "requires native Android storage probe"
    );
  },

  addProgressListener: (
    listener: (snapshot: AndroidDownloadSnapshot) => void
  ) => {
    if (isAndroidNative()) {
      return androidBridge.addDownloadProgressListener(listener);
    }
    return Promise.reject(
      new UnsupportedInBrowserError(
        "downloads.progressListener",
        "requires native Android staging-to-SAF download bridge"
      )
    );
  },
};

export const htmlGame = {
  launch: async (
    options: LaunchHtmlGameOptions
  ): Promise<LaunchHtmlGameResult> => {
    if (isAndroidNative()) {
      return androidBridge.launchHtmlGame(options);
    }
    throw new UnsupportedInBrowserError(
      "htmlGame.launch",
      "requires native Android isolated WebView game runner"
    );
  },
};

export const inAppBrowser = {
  open: async (
    options?: OpenInAppBrowserOptions
  ): Promise<InAppBrowserResult> => {
    if (isAndroidNative()) {
      return androidBridge.openInAppBrowser(options);
    }
    throw new UnsupportedInBrowserError(
      "browser.openInApp",
      "requires native Android isolated WebView browser activity"
    );
  },
};

export const embeddedBrowser = {
  show: async (options: EmbeddedBrowserShowOptions) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserShow(options);
    }
    return { visible: false };
  },
  updateBounds: async (options: EmbeddedBrowserBounds) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserUpdateBounds(options);
    }
    return { updated: false };
  },
  hide: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserHide(tabId);
    }
    return { visible: false };
  },
  loadUrl: async (url: string, tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserLoadUrl(url, tabId);
    }
    return { loaded: false };
  },
  goBack: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserGoBack(tabId);
    }
    return { handled: false };
  },
  goForward: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserGoForward(tabId);
    }
    return { handled: false };
  },
  reload: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserReload(tabId);
    }
    return { reloaded: false };
  },
  stop: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserStop(tabId);
    }
    return { stopped: false };
  },
  destroy: async (tabId?: string) => {
    if (isAndroidNative()) {
      return androidBridge.embeddedBrowserDestroy(tabId);
    }
    return { destroyed: false };
  },
  addStateListener: (listener: (state: EmbeddedBrowserState) => void) => {
    if (isAndroidNative()) {
      return androidBridge.addEmbeddedBrowserStateListener(listener);
    }
    return Promise.resolve({ remove: async () => {} });
  },
};

