import { actions } from "common/actions";
import {
  DownloadReason,
  type Build,
  type Cave,
  type CaveSummary,
  type CheckUpdateResult,
  type Download,
  type DownloadProgress,
  type Game,
  type GameUpdate,
  type GameUpdateChoice,
  type InstallEvent,
  type InstallGetUploadsResult,
  type InstallLocationSummary,
  type InstallQueueResult,
  type Upload,
} from "common/butlerd/messages";
import groupIdBy from "common/helpers/group-id-by";
import indexById from "common/helpers/index-by-id";
import type { Store } from "common/types";
import { Watcher } from "common/util/watcher";
import modals from "../modals";
import { ButlerUnavailableError } from "../errors";
import {
  androidBridge,
  isAndroidNative,
  type AndroidStorageInfo,
  type ButlerNotificationEvent,
} from "../native-bridge";
import {
  getAutoExportJobForGame,
  runAutoSafExportForGame,
} from "../auto-saf-export";
import {
  getAuthEpoch,
  isEpochCurrent,
  isSessionExpiredError,
} from "../session-lifecycle";

export const ANDROID_DEFAULT_INSTALL_LOCATION_ID = "android-default";

export const BUTLER_RPC_TIMEOUTS_MS = {
  downloadsDrive: 3_600_000,
  downloadsDriveCancel: 5_000,
  checkUpdate: 180_000,
  installPlan: 60_000,
  defaultCall: 30_000,
} as const;

export function getButlerRpcTimeoutMs(method: string): number {
  switch (method.trim()) {
    case "Downloads.Drive":
      return BUTLER_RPC_TIMEOUTS_MS.downloadsDrive;
    case "Downloads.Drive.Cancel":
      return BUTLER_RPC_TIMEOUTS_MS.downloadsDriveCancel;
    case "CheckUpdate":
      return BUTLER_RPC_TIMEOUTS_MS.checkUpdate;
    case "Install.GetUploads":
    case "Install.PlanUpload":
    case "Install.Queue":
    case "Install.Perform":
    case "Uninstall.Perform":
      return BUTLER_RPC_TIMEOUTS_MS.installPlan;
    default:
      return BUTLER_RPC_TIMEOUTS_MS.defaultCall;
  }
}

export function sanitizeUserErrorMessage(
  err: unknown,
  fallback: string
): string {
  const raw =
    typeof err === "string"
      ? err
      : err && typeof err === "object" && typeof (err as any).message === "string"
      ? (err as any).message
      : "";
  if (!raw.trim()) {
    return fallback;
  }
  // Strip raw stderr tails or PID diagnostic dumps if returned by an older native build.
  const cleaned = raw
    .replace(/\s*\(pid=[^)]*stderrTail=\[[\s\S]*$/i, "")
    .replace(/\s*stderrTail=\[[\s\S]*$/i, "")
    .trim();
  if (!cleaned) {
    return fallback;
  }
  if (/timed out/i.test(cleaned)) {
    return `${cleaned.replace(/\.+$/, "")}. Please retry or check your connection.`;
  }
  return cleaned;
}

export interface DownloadReactorDeps {
  isNativeAndroid: () => boolean;
  butlerdCall: <T = any>(
    method: string,
    params?: Record<string, unknown>,
    options?: { requestId?: string; timeoutMs?: number }
  ) => Promise<T>;
  butlerCancel: (
    requestId: string
  ) => Promise<{ cancelled: boolean; requestId: string }>;
  addNotificationListener: (
    listener: (event: ButlerNotificationEvent) => void
  ) => Promise<{ remove: () => Promise<void> }>;
  createRequestId: () => string;
  getStorageInfo?: () => Promise<AndroidStorageInfo>;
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
  getStorageInfo: () => androidBridge.getDownloadStorageInfo(),
};

let activeDriveRequestId: string | null = null;
let driveStartingOrRunning = false;
let inFlightDriveCancel: Promise<void> | null = null;
let inFlightDownloadsRefresh: Promise<void> | null = null;
let inFlightCavesRefresh: Promise<void> | null = null;
let inFlightUpdateCheck: Promise<void> | null = null;
let cachedInstallLocation: {
  epoch: number;
  locationId: string;
  installsPath: string;
  stagingPath: string;
} | null = null;

function isCancelledError(err: unknown): boolean {
  if (!err || typeof err !== "object") {
    return false;
  }
  const code = (err as { code?: unknown }).code;
  return code === "BUTLER_CANCELLED" || code === "CANCELLED";
}

function isContentUri(value: string): boolean {
  return value.trim().toLowerCase().startsWith("content://");
}

function canApplyAuthenticatedResult(store: Store, epoch: number): boolean {
  return isEpochCurrent(epoch) && store.getState().profile.profile !== null;
}

function handleExpiredIfNeeded(
  store: Store,
  err: unknown,
  epoch: number
): boolean {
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

/**
 * Ensures Butler has an app-private POSIX install location registered.
 * Strictly rejects `content://` SAF URIs because `libbutler.so` requires a real
 * filesystem directory path.
 */
export async function ensureAndroidInstallLocation(
  _store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<{
  locationId: string;
  installsPath: string;
  stagingPath: string;
}> {
  const epoch = getAuthEpoch();
  if (cachedInstallLocation && cachedInstallLocation.epoch === epoch) {
    return {
      locationId: cachedInstallLocation.locationId,
      installsPath: cachedInstallLocation.installsPath,
      stagingPath: cachedInstallLocation.stagingPath,
    };
  }

  const probe = deps.getStorageInfo ?? defaultDeps.getStorageInfo!;
  const storage = await probe();
  const installsPath = (storage.installsPath || "").trim();
  const stagingPath = (storage.stagingPath || "").trim();

  if (!installsPath || isContentUri(installsPath)) {
    throw new Error(
      "App-private POSIX install directory is unavailable (SAF content:// URIs cannot be passed to Butler)."
    );
  }
  if (!stagingPath || isContentUri(stagingPath)) {
    throw new Error(
      "App-private POSIX staging directory is unavailable (SAF content:// URIs cannot be passed to Butler)."
    );
  }

  const listed = await deps.butlerdCall<{
    installLocations?: InstallLocationSummary[];
  }>("Install.Locations.List", {});
  const locations = Array.isArray(listed?.installLocations)
    ? listed.installLocations
    : [];

  let existing = locations.find(
    (loc) =>
      loc.id === ANDROID_DEFAULT_INSTALL_LOCATION_ID ||
      loc.path === installsPath
  );
  if (!existing) {
    const added = await deps.butlerdCall<{
      installLocation?: InstallLocationSummary;
    }>("Install.Locations.Add", {
      id: ANDROID_DEFAULT_INSTALL_LOCATION_ID,
      path: installsPath,
    });
    existing = added?.installLocation ?? {
      id: ANDROID_DEFAULT_INSTALL_LOCATION_ID,
      path: installsPath,
      sizeInfo: {
        installedSize: 0,
        freeSize: storage.availableBytes,
        totalSize: storage.totalBytes,
      },
    };
  }

  const resolved = {
    epoch,
    locationId: existing.id || ANDROID_DEFAULT_INSTALL_LOCATION_ID,
    installsPath,
    stagingPath,
  };
  if (isEpochCurrent(epoch)) {
    cachedInstallLocation = resolved;
  }
  return {
    locationId: resolved.locationId,
    installsPath: resolved.installsPath,
    stagingPath: resolved.stagingPath,
  };
}

export async function refreshAndroidDownloads(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  if (inFlightDownloadsRefresh) {
    return inFlightDownloadsRefresh;
  }
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    const err = new ButlerUnavailableError("Downloads.List");
    store.dispatch(actions.statusMessage({ message: err.message }));
    return;
  }
  if (!store.getState().setup.done || !store.getState().profile.profile) {
    return;
  }
  const promise = (async () => {
    try {
      const res = await deps.butlerdCall<{ downloads?: Download[] }>(
        "Downloads.List",
        {},
        { timeoutMs: getButlerRpcTimeoutMs("Downloads.List") }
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
          message: sanitizeUserErrorMessage(
            err,
            "Could not refresh downloads list."
          ),
        })
      );
    }
  })().finally(() => {
    if (inFlightDownloadsRefresh === promise) {
      inFlightDownloadsRefresh = null;
    }
  });
  inFlightDownloadsRefresh = promise;
  return promise;
}

export async function refreshAndroidCaves(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  if (inFlightCavesRefresh) {
    return inFlightCavesRefresh;
  }
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    return;
  }
  if (!store.getState().setup.done || !store.getState().profile.profile) {
    return;
  }
  const promise = (async () => {
    try {
      const allCaves: Cave[] = [];
      let cursor: string | undefined;
      for (let page = 0; page < 20; page++) {
        const res = await deps.butlerdCall<{
          items?: Cave[];
          nextCursor?: string;
        }>(
          "Fetch.Caves",
          cursor ? { cursor } : {},
          { timeoutMs: getButlerRpcTimeoutMs("Fetch.Caves") }
        );
        if (!canApplyAuthenticatedResult(store, epoch)) {
          return;
        }
        if (Array.isArray(res?.items)) {
          allCaves.push(...res.items);
        }
        if (!res?.nextCursor) {
          break;
        }
        cursor = res.nextCursor;
      }
      if (!canApplyAuthenticatedResult(store, epoch)) {
        return;
      }
      // Only mark caves with stats.installedAt as installed in commons state.
      const installedSummaries: CaveSummary[] = allCaves
        .filter((cave) =>
          Boolean(cave?.id && cave?.game?.id && cave.stats?.installedAt)
        )
        .map((cave) => ({
          id: cave.id,
          gameId: cave.game.id,
          lastTouchedAt: cave.stats?.lastTouchedAt,
          secondsRun: cave.stats?.secondsRun ?? 0,
          installedSize: cave.installInfo?.installedSize ?? 0,
          localSecondsRun: cave.stats?.localSecondsRun,
          localLastRunAt: cave.stats?.localLastRunAt,
          interaction: cave.interaction,
        }));
      store.dispatch(
        actions.commonsUpdated({
          caves: indexById(installedSummaries),
          caveIdsByGameId: groupIdBy(installedSummaries, "gameId"),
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
          message: sanitizeUserErrorMessage(
            err,
            "Could not refresh installed games."
          ),
        })
      );
    }
  })().finally(() => {
    if (inFlightCavesRefresh === promise) {
      inFlightCavesRefresh = null;
    }
  });
  inFlightCavesRefresh = promise;
  return promise;
}

export interface QueueAndroidInstallParams {
  game: Game;
  uploadId?: number;
  upload?: Upload;
  build?: Build;
  caveId?: string;
  reason?: DownloadReason;
}

export interface QueueAndroidInstallOutcome {
  ok: boolean;
  result?: InstallQueueResult;
  errorCode?: string;
  errorMessage?: string;
}

export async function queueAndroidGameInstall(
  store: Store,
  params: QueueAndroidInstallParams,
  deps: DownloadReactorDeps = defaultDeps
): Promise<QueueAndroidInstallOutcome> {
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    const err = new ButlerUnavailableError("Install.Queue");
    store.dispatch(actions.statusMessage({ message: err.message }));
    return {
      ok: false,
      errorCode: "BUTLER_UNAVAILABLE",
      errorMessage: err.message,
    };
  }
  const rs = store.getState();
  if (!rs.setup.done || !rs.profile.profile) {
    return {
      ok: false,
      errorCode: "UNAUTHENTICATED",
      errorMessage: "Sign in to itch.io before downloading games.",
    };
  }

  try {
    const loc = await ensureAndroidInstallLocation(store, deps);
    if (!canApplyAuthenticatedResult(store, epoch)) {
      return { ok: false, errorCode: "SESSION_CHANGED" };
    }

    let chosenUpload: Upload | undefined = params.upload;
    if (!chosenUpload && !params.caveId) {
      const uploadsRes = await deps.butlerdCall<InstallGetUploadsResult>(
        "Install.GetUploads",
        {
          gameId: params.game.id,
          profileId: rs.profile.profile.id,
        }
      );
      if (!canApplyAuthenticatedResult(store, epoch)) {
        return { ok: false, errorCode: "SESSION_CHANGED" };
      }
      const compatible = Array.isArray(uploadsRes?.uploads)
        ? uploadsRes.uploads
        : [];
      const incompatible = Array.isArray(uploadsRes?.incompatibleUploads)
        ? uploadsRes.incompatibleUploads
        : [];
      if (params.uploadId !== undefined) {
        chosenUpload =
          compatible.find((u) => u.id === params.uploadId) ??
          incompatible.find((u) => u.id === params.uploadId);
      } else {
        chosenUpload = compatible[0] ?? incompatible[0];
      }
      if (!chosenUpload) {
        const message = "No downloadable uploads were found for this game.";
        store.dispatch(actions.statusMessage({ message }));
        return {
          ok: false,
          errorCode: "NO_UPLOADS",
          errorMessage: message,
        };
      }
    }

    const queueParams: Record<string, unknown> = {
      reason:
        params.reason ??
        (params.caveId ? DownloadReason.Update : DownloadReason.Install),
      game: params.game,
      ignoreInstallers: true,
      stagingFolder: loc.stagingPath,
      queueDownload: true,
      profileId: rs.profile.profile.id,
    };
    if (params.caveId) {
      queueParams.caveId = params.caveId;
    } else {
      queueParams.installLocationId = loc.locationId;
    }
    if (chosenUpload) {
      queueParams.upload = chosenUpload;
    }
    if (params.build) {
      queueParams.build = params.build;
    }

    const result = await deps.butlerdCall<InstallQueueResult>(
      "Install.Queue",
      queueParams,
      { timeoutMs: getButlerRpcTimeoutMs("Install.Queue") }
    );
    if (!canApplyAuthenticatedResult(store, epoch)) {
      return { ok: false, errorCode: "SESSION_CHANGED" };
    }

    store.dispatch(actions.downloadQueued({ item: result }));
    store.dispatch(actions.setDownloadsPaused({ paused: false }));
    await refreshAndroidDownloads(store, deps);
    return { ok: true, result };
  } catch (err: any) {
    if (!isEpochCurrent(epoch)) {
      return { ok: false, errorCode: "SESSION_CHANGED" };
    }
    if (handleExpiredIfNeeded(store, err, epoch)) {
      return { ok: false, errorCode: "SESSION_EXPIRED" };
    }
    const message = sanitizeUserErrorMessage(
      err,
      "Could not queue game download."
    );
    store.dispatch(actions.statusMessage({ message }));
    return {
      ok: false,
      errorCode: err?.code || "INSTALL_QUEUE_FAILED",
      errorMessage: message,
    };
  }
}

export async function checkAndroidGameUpdates(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  if (inFlightUpdateCheck) {
    return inFlightUpdateCheck;
  }
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    const err = new ButlerUnavailableError("CheckUpdate");
    store.dispatch(actions.statusMessage({ message: err.message }));
    return;
  }
  if (!store.getState().setup.done || !store.getState().profile.profile) {
    return;
  }

  const promise = (async () => {
    let listenerHandle: { remove: () => Promise<void> } | null = null;
    store.dispatch(
      actions.gameUpdateCheckStatus({ checking: true, progress: 0 })
    );
    try {
      listenerHandle = await deps.addNotificationListener((event) => {
        if (!canApplyAuthenticatedResult(store, epoch)) {
          return;
        }
        if (event.method === "GameUpdateAvailable") {
          const update = (event.params as { update?: GameUpdate } | undefined)
            ?.update;
          if (update?.caveId) {
            store.dispatch(actions.gameUpdateAvailable({ update }));
          }
        }
      });

      const res = await deps.butlerdCall<CheckUpdateResult>(
        "CheckUpdate",
        {},
        { timeoutMs: getButlerRpcTimeoutMs("CheckUpdate") }
      );
      if (!canApplyAuthenticatedResult(store, epoch)) {
        return;
      }
      const updates = Array.isArray(res?.updates) ? res.updates : [];
      for (const update of updates) {
        if (update?.caveId) {
          store.dispatch(actions.gameUpdateAvailable({ update }));
        }
      }
    } catch (err: any) {
      if (isEpochCurrent(epoch) && !handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: sanitizeUserErrorMessage(
              err,
              "Could not check for game updates."
            ),
          })
        );
      }
    } finally {
      if (listenerHandle) {
        listenerHandle.remove().catch(() => {});
      }
      if (isEpochCurrent(epoch)) {
        store.dispatch(
          actions.gameUpdateCheckStatus({ checking: false, progress: -1 })
        );
      }
    }
  })().finally(() => {
    if (inFlightUpdateCheck === promise) {
      inFlightUpdateCheck = null;
    }
  });
  inFlightUpdateCheck = promise;
  return promise;
}

export async function uninstallAndroidCave(
  store: Store,
  caveId: string,
  hard = true,
  deps: DownloadReactorDeps = defaultDeps
): Promise<{ ok: boolean; errorMessage?: string }> {
  const epoch = getAuthEpoch();
  if (!deps.isNativeAndroid()) {
    const err = new ButlerUnavailableError("Uninstall.Perform");
    store.dispatch(actions.statusMessage({ message: err.message }));
    return { ok: false, errorMessage: err.message };
  }
  try {
    await deps.butlerdCall(
      "Uninstall.Perform",
      { caveId, hard },
      { timeoutMs: getButlerRpcTimeoutMs("Uninstall.Perform") }
    );
    if (!canApplyAuthenticatedResult(store, epoch)) {
      return { ok: false, errorMessage: "Session changed." };
    }
    store.dispatch(actions.uninstallEnded({}));
    store.dispatch(
      actions.statusMessage({ message: "Game uninstalled and files removed." })
    );
    await refreshAndroidCaves(store, deps);
    return { ok: true };
  } catch (err: any) {
    if (!isEpochCurrent(epoch)) {
      return { ok: false, errorMessage: "Session changed." };
    }
    if (handleExpiredIfNeeded(store, err, epoch)) {
      return { ok: false, errorMessage: "Session expired." };
    }
    const message = sanitizeUserErrorMessage(
      err,
      "Could not uninstall game."
    );
    store.dispatch(actions.statusMessage({ message }));
    return { ok: false, errorMessage: message };
  }
}

export async function queueAndroidGameUpdate(
  store: Store,
  update: GameUpdate,
  choice: GameUpdateChoice,
  deps: DownloadReactorDeps = defaultDeps
): Promise<QueueAndroidInstallOutcome> {
  return queueAndroidGameInstall(
    store,
    {
      game: update.game,
      caveId: update.caveId,
      upload: choice.upload,
      build: choice.build,
      reason: DownloadReason.Update,
    },
    deps
  );
}

export async function cancelAndroidDownloadsDrive(
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  const requestId = activeDriveRequestId;
  activeDriveRequestId = null;
  if (!requestId || !deps.isNativeAndroid()) {
    driveStartingOrRunning = false;
    return;
  }
  const cancelWork = Promise.allSettled([
    // Send the real Butler protocol cancellation so the Go daemon stops its
    // active Downloads.Drive loop instead of leaving it orphaned.
    deps
      .butlerdCall(
        "Downloads.Drive.Cancel",
        {},
        { timeoutMs: BUTLER_RPC_TIMEOUTS_MS.downloadsDriveCancel }
      )
      .catch(() => {
        // Non-fatal: Butler may already be idle or shutting down.
      }),
    deps.butlerCancel(requestId).catch(() => {
      // Non-fatal: local request may have already resolved.
    }),
  ]).then(() => undefined);

  inFlightDriveCancel = cancelWork;
  try {
    await cancelWork;
  } finally {
    driveStartingOrRunning = false;
    if (inFlightDriveCancel === cancelWork) {
      inFlightDriveCancel = null;
    }
  }
}

export async function resetDownloadsOnLogout(
  store: Store,
  deps: DownloadReactorDeps = defaultDeps
): Promise<void> {
  cachedInstallLocation = null;
  await cancelAndroidDownloadsDrive(deps);
  store.dispatch(actions.setDownloadsPaused({ paused: true }));
  store.dispatch(actions.downloadsListed({ downloads: [] }));
  store.dispatch(
    actions.commonsUpdated({
      caves: {},
      caveIdsByGameId: {},
    })
  );
  store.dispatch(
    actions.gameUpdateCheckStatus({ checking: false, progress: -1 })
  );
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

  // Wait for any in-flight cancellation to settle before launching a new
  // Downloads.Drive loop so two queue drivers never overlap inside Butler.
  if (inFlightDriveCancel) {
    await inFlightDriveCancel;
    const latest = store.getState();
    if (!latest.setup.done || !latest.profile.profile || latest.downloads.paused) {
      return;
    }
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
          // Only mark a game installed after Butler finishes and verifies it.
          void refreshAndroidCaves(store, deps);
          const finishedDownload = params.download as Download | undefined;
          if (finishedDownload) {
            store.dispatch(
              actions.downloadEnded({
                download: finishedDownload,
                events: params.events as InstallEvent[] | undefined,
              })
            );
            const finishedGameId = Number(finishedDownload.game?.id ?? 0);
            if (finishedGameId > 0) {
              const pendingJob = getAutoExportJobForGame(finishedGameId);
              if (pendingJob && pendingJob.status === "pending") {
                void runAutoSafExportForGame(finishedGameId, {
                  caveId: finishedDownload.caveId || undefined,
                });
              }
            }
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

    await deps.butlerdCall(
      "Downloads.Drive",
      {},
      {
        requestId,
        timeoutMs: getButlerRpcTimeoutMs("Downloads.Drive"),
      }
    );
  } catch (err: any) {
    if (!isCancelledError(err) && isEpochCurrent(epoch)) {
      if (!handleExpiredIfNeeded(store, err, epoch)) {
        store.dispatch(
          actions.statusMessage({
            message: sanitizeUserErrorMessage(
              err,
              "Download queue stopped unexpectedly."
            ),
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

  watcher.on(actions.queueGame, async (store, action) => {
    const { game, caveId, uploadId } = action.payload;
    if (!deps.isNativeAndroid()) {
      const err = new ButlerUnavailableError("queueGame");
      store.dispatch(actions.statusMessage({ message: err.message }));
      return;
    }

    const rs = store.getState();
    const profileId = rs.profile.profile?.id;
    const targetCaveId =
      caveId ??
      (() => {
        const ids = rs.commons.caveIdsByGameId[String(game.id)] ?? [];
        return ids.length === 1 ? ids[0] : undefined;
      })();

    // Match official desktop src/main/reactors/tasks/queue-game.ts:
    // If a cave is already installed, launch it instead of re-downloading.
    if (targetCaveId) {
      try {
        const res = await deps.butlerdCall<{ cave?: Cave }>("Fetch.Cave", {
          caveId: targetCaveId,
          profileId,
        });
        if (res?.cave) {
          store.dispatch(actions.queueLaunch({ cave: res.cave }));
          return;
        }
      } catch (err) {
        store.dispatch(
          actions.statusMessage({
            message: sanitizeUserErrorMessage(
              err,
              "Could not load installed game to launch."
            ),
          })
        );
        return;
      }
    }

    const knownCaveIds = rs.commons.caveIdsByGameId[String(game.id)] ?? [];
    if (knownCaveIds.length > 1) {
      store.dispatch(actions.manageGame({ game }));
      return;
    }

    store.dispatch(actions.queueGameInstall({ game, uploadId }));
  });

  watcher.on(actions.queueGameInstall, async (store, action) => {
    const { game, uploadId } = action.payload;
    if (!deps.isNativeAndroid()) {
      const err = new ButlerUnavailableError("Install.Queue");
      store.dispatch(actions.statusMessage({ message: err.message }));
      return;
    }

    const existing = store.getState().winds.root?.modals ?? [];
    if (
      existing.some(
        (m) =>
          m.widget === modals.planInstall.key &&
          (m.widgetParams as any)?.game?.id === game.id
      )
    ) {
      return;
    }

    store.dispatch(
      actions.openModal(
        modals.planInstall.make({
          wind: "root",
          title: game.title,
          message: "",
          widgetParams: {
            game,
            uploadId,
          },
        })
      )
    );
  });

  watcher.on(actions.checkForGameUpdates, async (store) => {
    await checkAndroidGameUpdates(store, deps);
  });

  watcher.on(actions.queueGameUpdate, async (store, action) => {
    await queueAndroidGameUpdate(
      store,
      action.payload.update,
      action.payload.choice,
      deps
    );
  });

  watcher.on(actions.queueAllGameUpdates, async (store) => {
    const updates = Object.values(store.getState().gameUpdates?.updates ?? {});
    for (const update of updates) {
      if (update.direct && update.choices.length > 0) {
        await queueAndroidGameUpdate(store, update, update.choices[0], deps);
      }
    }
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
            message: sanitizeUserErrorMessage(
              err,
              "Could not clear finished downloads."
            ),
          })
        );
      }
    }
  });

  watcher.on(actions.showDownloadError, async (store, action) => {
    const id = action.payload.id;
    const item = store.getState().downloads.items[id];
    const gameTitle = item?.game?.title || "Download";
    const friendly = sanitizeUserErrorMessage(
      item?.errorMessage || item?.error,
      "The download encountered an error. Check your network connection and available storage, then retry."
    );
    store.dispatch(
      actions.statusMessage({
        message: `${gameTitle}: ${friendly}`,
      })
    );
  });

  watcher.on(actions.queueCaveUninstall, async (store, action) => {
    await uninstallAndroidCave(store, action.payload.caveId, true, deps);
  });
}

export function resetDownloadReactorStateForTests(): void {
  activeDriveRequestId = null;
  driveStartingOrRunning = false;
  inFlightDriveCancel = null;
  inFlightDownloadsRefresh = null;
  inFlightCavesRefresh = null;
  inFlightUpdateCheck = null;
  cachedInstallLocation = null;
}
