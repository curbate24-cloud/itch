import { actions } from "common/actions";
import type { Download, DownloadProgress, InstallEvent } from "common/butlerd/messages";
import type { Store } from "common/types";
import { Watcher } from "common/util/watcher";
import { ButlerUnavailableError } from "../errors";
import {
  androidBridge,
  isAndroidNative,
  type ButlerNotificationEvent,
} from "../native-bridge";
import {
  getAuthEpoch,
  isEpochCurrent,
  isSessionExpiredError,
} from "../session-lifecycle";

export interface DownloadReactorDeps {
  isNativeAndroid: () => boolean;
  butlerdCall: <T = any>(
    method: string,
    params?: Record<string, unknown>,
    options?: { requestId?: string; timeoutMs?: number }
  ) => Promise<T>;
  butlerCancel: (requestId: string) => Promise<{ cancelled: boolean; requestId: string }>;
  addNotificationListener: (
    listener: (event: ButlerNotificationEvent) => void
  ) => Promise<{ remove: () => Promise<void> }>;
  createRequestId: () => string;
}

const defaultDeps: DownloadReactorDeps = {
  isNativeAndroid: isAndroidNative,
  butlerdCall: (method, params, options) =>
    androidBridge.butlerdCall(method, params, options),
  butlerCancel: (requestId) => androidBridge.butlerCancel(requestId),
  addNotificationListener: (listener) =>
    androidBridge.addButlerNotificationListener(listener),
  createRequestId: () =>
    `android-downloads-drive-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
};

let activeDriveRequestId: string | null = null;
let driveStartingOrRunning = false;

function isCancelledError(err: unknown): boolean {
  if (!err || typeof err !== "object") {
    return false;
  }
  const code = (err as { code?: unknown }).code;
  return code === "BUTLER_CANCELLED" || code === "CANCELLED";
}

function canApplyAuthenticatedResult(store: Store, epoch: number): boolean {
  return isEpochCurrent(epoch) && store.getState().profile.profile !== null;
}

function handleExpiredIfNeeded(store: Store, err: unknown, epoch: number): boolean {
  if (!isEpochCurrent(epoch) || !isSessionExpiredError(err)) {
    return false;
  }
  store.dispatch(
    actions.statusMessage({
      message: "Your itch.io session expired. Please sign in again.",
    })
  );
  store.dispatch(actions.requestLogout({}));
  return true;
}

export async function refreshAndroidDownloads(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    const err = new ButlerUnavailableError("Downloads.List");
    store.dispatch(actions.statusMessage({ message: err.message }));
    return;
  }
  if (!store.getState().setup.done || !store.getState().profile.profile) {
    return;
  }
  try {
    const res = await deps.butlerdCall<{ downloads?: Download[] }>(
      "Downloads.List",
      {}
    );
    if (!canApplyAuthenticatedResult(store, epoch)) {
      return;
    }
    store.dispatch(
      actions.downloadsListed({
        downloads: Array.isArray(res?.downloads) ? res.downloads : [],
      })
    );
  } catch (err: any) {
    if (!isEpochCurrent(epoch)) {
      return;
    }
    if (handleExpiredIfNeeded(store, err, epoch)) {
      return;
    }
    store.dispatch(
      actions.statusMessage({
        message: err?.message || "Could not refresh downloads list.",
      })
    );
  }
}

export async function cancelAndroidDownloadsDrive(
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  const requestId = activeDriveRequestId;
  activeDriveRequestId = null;
  driveStartingOrRunning = false;
  if (!requestId || !deps.isNativeAndroid()) {
    return;
  }
  try {
    await deps.butlerCancel(requestId);
  } catch {
    // Non-fatal: Butler may have already ended the drive call.
  }
}

export async function resetDownloadsOnLogout(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  await cancelAndroidDownloadsDrive(deps);
  store.dispatch(actions.setDownloadsPaused({ paused: true }));
  store.dispatch(actions.downloadsListed({ downloads: [] }));
}

async function pollDrive(
  store: Store,
  deps: DownloadReactorDeps
): Promise<void> {
  if (!deps.isNativeAndroid()) {
    return;
  }
  const rs = store.getState();
  if (!rs.setup.done || !rs.profile.profile) {
    await cancelAndroidDownloadsDrive(deps);
    return;
  }

  if (rs.downloads.paused) {
    await cancelAndroidDownloadsDrive(deps);
    return;
  }

  if (driveStartingOrRunning) {
    return;
  }

  const epoch = getAuthEpoch();
  const requestId = deps.createRequestId();
  driveStartingOrRunning = true;
  activeDriveRequestId = requestId;

  let listenerHandle: { remove: () => Promise<void> } | null = null;
  try {
    listenerHandle = await deps.addNotificationListener((event) => {
      if (!canApplyAuthenticatedResult(store, epoch)) {
        return;
      }
      const params = (event.params ?? {}) as Record<string, any>;
      switch (event.method) {
        case "Downloads.Drive.Started":
        case "Downloads.Drive.Discarded":
        case "Downloads.Drive.Errored":
          void refreshAndroidDownloads(store, deps);
          break;
        case "Downloads.Drive.Finished": {
          void refreshAndroidDownloads(store, deps);
          if (params.download) {
            store.dispatch(
              actions.downloadEnded({
                download: params.download as Download,
                events: params.events as InstallEvent[] | undefined,
              })
            );
          }
          break;
        }
        case "Downloads.Drive.Progress": {
          if (params.download && params.progress) {
            store.dispatch(
              actions.downloadProgress({
                download: params.download as Download,
                progress: params.progress as DownloadProgress,
                speedHistory: Array.isArray(params.speedHistory)
                  ? (params.speedHistory as number[])
                  : store.getState().downloads.speeds,
              })
            );
          }
          break;
        }
        default:
          break;
      }
    });

    await deps.butlerdCall("Downloads.Drive", {}, { requestId });
  } catch (err: any) {
    if (!isCancelledError(err) && isEpochCurrent(epoch)) {
      if (!handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || "Download queue stopped unexpectedly.",
          })
        );
      }
    }
  } finally {
    if (listenerHandle) {
      listenerHandle.remove().catch(() => {});
    }
    if (activeDriveRequestId === requestId) {
      activeDriveRequestId = null;
      driveStartingOrRunning = false;
    }
  }
}

export function registerAndroidDownloadReactors(
  watcher: Watcher,
  deps: DownloadReactorDeps = defaultDeps
): void {
  watcher.on(actions.refreshDownloads, async (store) => {
    await refreshAndroidDownloads(store, deps);
  });

  watcher.on(actions.downloadQueued, async (store) => {
    await refreshAndroidDownloads(store, deps);
  });

  watcher.on(actions.setDownloadsPaused, async (store) => {
    await pollDrive(store, deps);
  });

  watcher.on(actions.prioritizeDownload, async (store, action) => {
    const epoch = getAuthEpoch();
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: new ButlerUnavailableError("Downloads.Prioritize").message,
        })
      );
      return;
    }
    try {
      await deps.butlerdCall("Downloads.Prioritize", {
        downloadId: action.payload.id,
      });
      if (canApplyAuthenticatedResult(store, epoch)) {
        await refreshAndroidDownloads(store, deps);
      }
    } catch (err: any) {
      if (isEpochCurrent(epoch) && !handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || "Could not prioritize download.",
          })
        );
      }
    }
  });

  watcher.on(actions.discardDownload, async (store, action) => {
    const epoch = getAuthEpoch();
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: new ButlerUnavailableError("Downloads.Discard").message,
        })
      );
      return;
    }
    try {
      await deps.butlerdCall("Downloads.Discard", {
        downloadId: action.payload.id,
      });
      if (canApplyAuthenticatedResult(store, epoch)) {
        await refreshAndroidDownloads(store, deps);
      }
    } catch (err: any) {
      if (isEpochCurrent(epoch) && !handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || "Could not discard download.",
          })
        );
      }
    }
  });

  watcher.on(actions.retryDownload, async (store, action) => {
    const epoch = getAuthEpoch();
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: new ButlerUnavailableError("Downloads.Retry").message,
        })
      );
      return;
    }
    try {
      await deps.butlerdCall("Downloads.Retry", {
        downloadId: action.payload.id,
      });
      if (canApplyAuthenticatedResult(store, epoch)) {
        await refreshAndroidDownloads(store, deps);
      }
    } catch (err: any) {
      if (isEpochCurrent(epoch) && !handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || "Could not retry download.",
          })
        );
      }
    }
  });

  watcher.on(actions.clearFinishedDownloads, async (store) => {
    const epoch = getAuthEpoch();
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: new ButlerUnavailableError("Downloads.ClearFinished").message,
        })
      );
      return;
    }
    try {
      await deps.butlerdCall("Downloads.ClearFinished", {});
      if (canApplyAuthenticatedResult(store, epoch)) {
        await refreshAndroidDownloads(store, deps);
      }
    } catch (err: any) {
      if (isEpochCurrent(epoch) && !handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || "Could not clear finished downloads.",
          })
        );
      }
    }
  });
}

export function resetDownloadReactorStateForTests(): void {
  activeDriveRequestId = null;
  driveStartingOrRunning = false;
}
