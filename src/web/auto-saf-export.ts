import type { Cave } from "common/butlerd/messages";
import {
  butlerd,
  downloads,
  type AndroidDownloadSnapshot,
  type AndroidStorageInfo,
  type DownloadExportDirectoryToSafOptions,
  type SafDuplicatePolicy,
} from "./bridge";
import { isAndroidNative } from "./native-bridge";
import { isValidSafContentUri, type SafKeyValueStorage } from "./saf-locations";
import { getAuthEpoch, isEpochCurrent } from "./session-lifecycle";

export const APP_PRIVATE_DESTINATION_ID = "android-default";

const PREFERRED_DESTINATION_KEY = "itch_android_install_destination_v1";
const AUTO_EXPORT_JOBS_KEY = "itch_android_auto_saf_exports_v1";

export type AutoSafExportStatus =
  | "pending"
  | "exporting"
  | "completed"
  | "failed"
  | "cancelled";

export interface AutoSafExportJob {
  gameId: number;
  gameTitle: string;
  folderName: string;
  treeUri: string;
  destinationLabel: string;
  caveId: string | null;
  sourceSubdir: string | null;
  downloadId: string | null;
  duplicatePolicy: SafDuplicatePolicy;
  status: AutoSafExportStatus;
  filesCompleted: number;
  totalFiles: number;
  failedCount: number;
  currentFile: string | null;
  bytesTransferred: number;
  totalBytes: number;
  errorCode: string | null;
  errorMessage: string | null;
  updatedAtMs: number;
}

export interface AutoSafExportDeps {
  isNativeAndroid: () => boolean;
  storage: SafKeyValueStorage;
  getStorageInfo: () => Promise<AndroidStorageInfo>;
  fetchCave: (caveId: string) => Promise<{ cave?: Cave }>;
  fetchCaves?: () => Promise<{ items?: Cave[] }>;
  exportDirectoryToSaf: (
    options: DownloadExportDirectoryToSafOptions
  ) => Promise<AndroidDownloadSnapshot>;
  cancelDownload: (
    downloadId: string
  ) => Promise<{ cancelled: boolean; downloadId: string }>;
  now: () => number;
}

function createDefaultStorage(): SafKeyValueStorage {
  return {
    getItem(key: string): string | null {
      try {
        return typeof window !== "undefined" && window.localStorage
          ? window.localStorage.getItem(key)
          : null;
      } catch {
        return null;
      }
    },
    setItem(key: string, value: string): void {
      try {
        if (typeof window !== "undefined" && window.localStorage) {
          window.localStorage.setItem(key, value);
        }
      } catch {
        // Ignore quota or restricted storage errors.
      }
    },
    removeItem(key: string): void {
      try {
        if (typeof window !== "undefined" && window.localStorage) {
          window.localStorage.removeItem(key);
        }
      } catch {
        // Ignore storage errors.
      }
    },
  };
}

const dummyStore = { getState: () => ({} as any), dispatch: () => {} } as any;

export const defaultAutoSafExportDeps: AutoSafExportDeps = {
  isNativeAndroid: isAndroidNative,
  storage: createDefaultStorage(),
  getStorageInfo: () => downloads.storageInfo(),
  fetchCave: (caveId) =>
    butlerd.rcall(dummyStore, console as any, "Fetch.Cave", { caveId }),
  fetchCaves: () =>
    butlerd.rcall(dummyStore, console as any, "Fetch.Caves", {}),
  exportDirectoryToSaf: (options) => downloads.exportDirectoryToSaf(options),
  cancelDownload: (downloadId) => downloads.cancel(downloadId),
  now: () => Date.now(),
};

type JobsListener = (jobs: AutoSafExportJob[]) => void;

const listeners = new Set<JobsListener>();
const inFlightGameExports = new Map<number, Promise<AutoSafExportJob | null>>();

function notifyListeners(deps: AutoSafExportDeps): void {
  const snapshot = getAutoExportJobs(deps);
  for (const listener of listeners) {
    try {
      listener(snapshot);
    } catch {
      // Never break sibling subscribers.
    }
  }
}

export function subscribeAutoExportJobs(
  listener: JobsListener,
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): () => void {
  listeners.add(listener);
  try {
    listener(getAutoExportJobs(deps));
  } catch {
    // Ignore initial callback errors.
  }
  return () => {
    listeners.delete(listener);
  };
}

/**
 * Produces a safe, single-segment directory name suitable for Android SAF
 * folder creation without path separators, traversal, or control characters.
 */
export function sanitizeExportFolderName(
  title: string | null | undefined,
  gameId: number
): string {
  const fallback = `game-${Math.max(0, Math.floor(gameId || 0)) || "export"}`;
  if (!title || typeof title !== "string") {
    return fallback;
  }
  const cleaned = title
    .replace(/[\u0000-\u001F\u007F]/g, "")
    .replace(/[\\/:*?"<>|]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .replace(/^\.+/, "")
    .replace(/[. ]+$/, "")
    .slice(0, 80)
    .trim();
  if (!cleaned || cleaned === "." || cleaned === "..") {
    return fallback;
  }
  return cleaned;
}

/**
 * Extracts a safe relative game directory inside app-private Butler installs.
 * Always rejects traversal or non-child paths.
 */
export function getRelativeInstallSubdir(
  installFolder: string | undefined,
  installsPath: string | undefined
): string | null {
  if (!installFolder || !installsPath) {
    return null;
  }
  const normalizedRoot = installsPath.replace(/\/+$/, "");
  const normalizedFolder = installFolder.replace(/\/+$/, "");
  if (!normalizedRoot || !normalizedFolder.startsWith(`${normalizedRoot}/`)) {
    return null;
  }
  const rel = normalizedFolder.slice(normalizedRoot.length + 1);
  if (!rel || rel.includes("..") || rel.includes("\\") || rel.includes(":")) {
    return null;
  }
  return rel;
}

/**
 * Returns the user's persisted default install destination:
 * - `"android-default"` for app-private Butler POSIX storage only
 * - a validated `content://` SAF tree URI for download+verify -> automatic full-directory export
 */
export function getPreferredInstallDestination(
  deps: Pick<AutoSafExportDeps, "storage"> = defaultAutoSafExportDeps
): string {
  const raw = deps.storage.getItem(PREFERRED_DESTINATION_KEY);
  if (!raw || raw.trim() === APP_PRIVATE_DESTINATION_ID) {
    return APP_PRIVATE_DESTINATION_ID;
  }
  return isValidSafContentUri(raw) ? raw.trim() : APP_PRIVATE_DESTINATION_ID;
}

export function setPreferredInstallDestination(
  destination: string | null | undefined,
  deps: Pick<AutoSafExportDeps, "storage"> = defaultAutoSafExportDeps
): string {
  const trimmed = (destination ?? "").trim();
  if (!trimmed || trimmed === APP_PRIVATE_DESTINATION_ID) {
    deps.storage.setItem(PREFERRED_DESTINATION_KEY, APP_PRIVATE_DESTINATION_ID);
    return APP_PRIVATE_DESTINATION_ID;
  }
  if (!isValidSafContentUri(trimmed)) {
    throw new Error(
      "Install destination must be app-private storage or a valid Android SAF content:// folder URI."
    );
  }
  deps.storage.setItem(PREFERRED_DESTINATION_KEY, trimmed);
  return trimmed;
}

function readJobsMap(
  deps: Pick<AutoSafExportDeps, "storage">
): Record<string, AutoSafExportJob> {
  const raw = deps.storage.getItem(AUTO_EXPORT_JOBS_KEY);
  if (!raw) {
    return {};
  }
  try {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {};
    }
    const result: Record<string, AutoSafExportJob> = {};
    for (const [key, val] of Object.entries(parsed)) {
      if (!val || typeof val !== "object") continue;
      const obj = val as Partial<AutoSafExportJob>;
      const gameId = Number(obj.gameId);
      if (!Number.isFinite(gameId) || gameId <= 0) continue;
      if (!isValidSafContentUri(obj.treeUri)) continue;
      const status =
        obj.status === "pending" ||
        obj.status === "exporting" ||
        obj.status === "completed" ||
        obj.status === "failed" ||
        obj.status === "cancelled"
          ? obj.status
          : "failed";
      result[key] = {
        gameId,
        gameTitle: typeof obj.gameTitle === "string" ? obj.gameTitle : `Game ${gameId}`,
        folderName: sanitizeExportFolderName(obj.folderName || obj.gameTitle, gameId),
        treeUri: obj.treeUri!.trim(),
        destinationLabel:
          typeof obj.destinationLabel === "string" && obj.destinationLabel.trim()
            ? obj.destinationLabel.trim()
            : obj.treeUri!.trim(),
        caveId: typeof obj.caveId === "string" && obj.caveId ? obj.caveId : null,
        sourceSubdir:
          typeof obj.sourceSubdir === "string" && obj.sourceSubdir
            ? obj.sourceSubdir
            : null,
        downloadId:
          typeof obj.downloadId === "string" && obj.downloadId ? obj.downloadId : null,
        duplicatePolicy:
          obj.duplicatePolicy === "replace" ||
          obj.duplicatePolicy === "error" ||
          obj.duplicatePolicy === "skip"
            ? obj.duplicatePolicy
            : "skip",
        status,
        filesCompleted: Math.max(0, Math.floor(Number(obj.filesCompleted) || 0)),
        totalFiles: Math.max(0, Math.floor(Number(obj.totalFiles) || 0)),
        failedCount: Math.max(0, Math.floor(Number(obj.failedCount) || 0)),
        currentFile: typeof obj.currentFile === "string" ? obj.currentFile : null,
        bytesTransferred: Math.max(0, Number(obj.bytesTransferred) || 0),
        totalBytes: Math.max(0, Number(obj.totalBytes) || 0),
        errorCode: typeof obj.errorCode === "string" ? obj.errorCode : null,
        errorMessage:
          typeof obj.errorMessage === "string" ? obj.errorMessage : null,
        updatedAtMs: Math.max(0, Number(obj.updatedAtMs) || 0),
      };
    }
    return result;
  } catch {
    return {};
  }
}

function writeJobsMap(
  map: Record<string, AutoSafExportJob>,
  deps: AutoSafExportDeps
): void {
  try {
    deps.storage.setItem(AUTO_EXPORT_JOBS_KEY, JSON.stringify(map));
  } catch {
    // Ignore storage errors honestly.
  }
  notifyListeners(deps);
}

export function getAutoExportJobs(
  deps: Pick<AutoSafExportDeps, "storage"> = defaultAutoSafExportDeps
): AutoSafExportJob[] {
  return Object.values(readJobsMap(deps)).sort(
    (a, b) => b.updatedAtMs - a.updatedAtMs
  );
}

export function getAutoExportJobForGame(
  gameId: number,
  deps: Pick<AutoSafExportDeps, "storage"> = defaultAutoSafExportDeps
): AutoSafExportJob | null {
  if (!Number.isFinite(gameId) || gameId <= 0) {
    return null;
  }
  const map = readJobsMap(deps);
  return map[String(gameId)] ?? null;
}

export function enqueueAutoSafExport(
  params: {
    gameId: number;
    gameTitle: string;
    treeUri: string;
    destinationLabel?: string;
    caveId?: string | null;
    sourceSubdir?: string | null;
    duplicatePolicy?: SafDuplicatePolicy;
  },
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): AutoSafExportJob {
  if (!isValidSafContentUri(params.treeUri)) {
    throw new Error(
      "Auto-export destination must be a valid Android SAF content:// folder URI."
    );
  }
  const map = readJobsMap(deps);
  const job: AutoSafExportJob = {
    gameId: params.gameId,
    gameTitle: params.gameTitle || `Game ${params.gameId}`,
    folderName: sanitizeExportFolderName(params.gameTitle, params.gameId),
    treeUri: params.treeUri.trim(),
    destinationLabel:
      params.destinationLabel?.trim() || params.treeUri.trim(),
    caveId: params.caveId ?? null,
    sourceSubdir: params.sourceSubdir ?? null,
    downloadId: null,
    duplicatePolicy: params.duplicatePolicy ?? "skip",
    status: "pending",
    filesCompleted: 0,
    totalFiles: 0,
    failedCount: 0,
    currentFile: null,
    bytesTransferred: 0,
    totalBytes: 0,
    errorCode: null,
    errorMessage: null,
    updatedAtMs: deps.now(),
  };
  map[String(params.gameId)] = job;
  writeJobsMap(map, deps);
  return job;
}

export function updateAutoExportJob(
  gameId: number,
  patch: Partial<AutoSafExportJob>,
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): AutoSafExportJob | null {
  const map = readJobsMap(deps);
  const existing = map[String(gameId)];
  if (!existing) {
    return null;
  }
  const updated: AutoSafExportJob = {
    ...existing,
    ...patch,
    gameId: existing.gameId,
    updatedAtMs: deps.now(),
  };
  map[String(gameId)] = updated;
  writeJobsMap(map, deps);
  return updated;
}

export function applyDownloadSnapshotToAutoExportJob(
  snapshot: AndroidDownloadSnapshot,
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): AutoSafExportJob | null {
  if (!snapshot.downloadId) {
    return null;
  }
  const map = readJobsMap(deps);
  const match = Object.values(map).find(
    (job) => job.downloadId === snapshot.downloadId
  );
  if (!match) {
    return null;
  }
  const mappedStatus: AutoSafExportStatus =
    snapshot.phase === "completed"
      ? "completed"
      : snapshot.phase === "cancelled"
      ? "cancelled"
      : snapshot.phase === "failed"
      ? "failed"
      : "exporting";
  const updated: AutoSafExportJob = {
    ...match,
    status: mappedStatus,
    filesCompleted: snapshot.filesCompleted,
    totalFiles: snapshot.totalFiles,
    failedCount: snapshot.failedCount,
    currentFile: snapshot.currentFile,
    bytesTransferred: snapshot.bytesTransferred,
    totalBytes: snapshot.totalBytes,
    errorCode: snapshot.errorCode,
    errorMessage: snapshot.errorMessage,
    updatedAtMs: deps.now(),
  };
  map[String(match.gameId)] = updated;
  writeJobsMap(map, deps);
  return updated;
}

export function clearAutoExportJob(
  gameId: number,
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): void {
  const map = readJobsMap(deps);
  if (!(String(gameId) in map)) {
    return;
  }
  delete map[String(gameId)];
  writeJobsMap(map, deps);
}

export function clearFinishedAutoExportJobs(
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): number {
  const map = readJobsMap(deps);
  let removed = 0;
  for (const [key, job] of Object.entries(map)) {
    if (
      job.status === "completed" ||
      job.status === "cancelled" ||
      job.status === "failed"
    ) {
      delete map[key];
      removed++;
    }
  }
  if (removed > 0) {
    writeJobsMap(map, deps);
  }
  return removed;
}

async function resolveCaveInstallSubdir(
  job: AutoSafExportJob,
  caveIdHint: string | undefined,
  deps: AutoSafExportDeps
): Promise<{ caveId: string | null; sourceSubdir: string | null }> {
  const storage = await deps.getStorageInfo();
  const installsPath = storage.installsPath || "";

  if (job.sourceSubdir) {
    return { caveId: caveIdHint ?? job.caveId, sourceSubdir: job.sourceSubdir };
  }

  const targetCaveId = caveIdHint || job.caveId;
  if (targetCaveId) {
    const caveRes = await deps.fetchCave(targetCaveId);
    const subdir = getRelativeInstallSubdir(
      caveRes?.cave?.installInfo?.installFolder,
      installsPath
    );
    if (subdir) {
      return { caveId: targetCaveId, sourceSubdir: subdir };
    }
  }

  if (deps.fetchCaves) {
    const listed = await deps.fetchCaves();
    const match = (listed?.items ?? []).find(
      (cave) => Number(cave?.game?.id) === job.gameId && Boolean(cave?.stats?.installedAt)
    );
    if (match) {
      const subdir = getRelativeInstallSubdir(
        match.installInfo?.installFolder,
        installsPath
      );
      if (subdir) {
        return { caveId: match.id, sourceSubdir: subdir };
      }
    }
  }

  return { caveId: targetCaveId ?? null, sourceSubdir: null };
}

/**
 * Runs a full-directory SAF export for a verified game in app-private storage.
 * Preserves the verified app-private copy on any error or cancellation so users
 * can retry cleanly with one tap.
 */
export async function runAutoSafExportForGame(
  gameId: number,
  options?: {
    caveId?: string;
    sourceSubdir?: string;
    force?: boolean;
  },
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): Promise<AutoSafExportJob | null> {
  if (!deps.isNativeAndroid()) {
    return null;
  }
  const existingFlight = inFlightGameExports.get(gameId);
  if (existingFlight) {
    return existingFlight;
  }
  const job = getAutoExportJobForGame(gameId, deps);
  if (!job) {
    return null;
  }
  if (!options?.force && job.status !== "pending") {
    return job;
  }

  const epoch = getAuthEpoch();
  const promise = (async (): Promise<AutoSafExportJob | null> => {
    const downloadId = `game-${gameId}-direxport-${deps.now()}`;
    if (options?.sourceSubdir) {
      updateAutoExportJob(
        gameId,
        { sourceSubdir: options.sourceSubdir },
        deps
      );
    }

    let resolvedSubdir: string | null = options?.sourceSubdir ?? job.sourceSubdir;
    let resolvedCaveId: string | null = options?.caveId ?? job.caveId;

    try {
      if (!resolvedSubdir) {
        const resolved = await resolveCaveInstallSubdir(
          job,
          options?.caveId,
          deps
        );
        resolvedCaveId = resolved.caveId;
        resolvedSubdir = resolved.sourceSubdir;
      }

      if (!isEpochCurrent(epoch)) {
        return updateAutoExportJob(
          gameId,
          {
            status: "cancelled",
            errorCode: "SESSION_CHANGED",
            errorMessage: "Export stopped because the active account changed.",
          },
          deps
        );
      }

      if (!resolvedSubdir) {
        return updateAutoExportJob(
          gameId,
          {
            caveId: resolvedCaveId,
            status: "failed",
            errorCode: "INSTALL_FOLDER_MISSING",
            errorMessage:
              "Could not locate the verified game folder in app-private storage. Your download is still saved internally; retry after refreshing.",
          },
          deps
        );
      }

      updateAutoExportJob(
        gameId,
        {
          caveId: resolvedCaveId,
          sourceSubdir: resolvedSubdir,
          downloadId,
          status: "exporting",
          errorCode: null,
          errorMessage: null,
          currentFile: null,
        },
        deps
      );

      const snapshot = await deps.exportDirectoryToSaf({
        downloadId,
        sourceSubdir: resolvedSubdir,
        treeUri: job.treeUri,
        folderName: job.folderName,
        duplicatePolicy: job.duplicatePolicy,
        sourceKind: "installs",
      });

      const finalStatus: AutoSafExportStatus =
        snapshot.phase === "completed"
          ? "completed"
          : snapshot.phase === "cancelled"
          ? "cancelled"
          : "failed";

      return updateAutoExportJob(
        gameId,
        {
          status: finalStatus,
          filesCompleted: snapshot.filesCompleted,
          totalFiles: snapshot.totalFiles,
          failedCount: snapshot.failedCount,
          currentFile: snapshot.currentFile,
          bytesTransferred: snapshot.bytesTransferred,
          totalBytes: snapshot.totalBytes,
          errorCode: snapshot.errorCode,
          errorMessage:
            finalStatus === "completed"
              ? null
              : snapshot.errorMessage ||
                "Export did not finish. Verified files remain safely installed inside the app.",
        },
        deps
      );
    } catch (err: any) {
      return updateAutoExportJob(
        gameId,
        {
          caveId: resolvedCaveId,
          sourceSubdir: resolvedSubdir,
          status: "failed",
          errorCode: err?.code || "EXPORT_ERROR",
          errorMessage:
            err?.message ||
            "Could not export game folder. Verified files remain safely installed inside the app.",
        },
        deps
      );
    }
  })().finally(() => {
    inFlightGameExports.delete(gameId);
  });

  inFlightGameExports.set(gameId, promise);
  return promise;
}

export async function retryAutoSafExport(
  gameId: number,
  options?: { caveId?: string; sourceSubdir?: string },
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): Promise<AutoSafExportJob | null> {
  const existing = getAutoExportJobForGame(gameId, deps);
  if (!existing) {
    return null;
  }
  updateAutoExportJob(
    gameId,
    {
      status: "pending",
      errorCode: null,
      errorMessage: null,
      failedCount: 0,
    },
    deps
  );
  return runAutoSafExportForGame(
    gameId,
    {
      caveId: options?.caveId ?? existing.caveId ?? undefined,
      sourceSubdir: options?.sourceSubdir ?? existing.sourceSubdir ?? undefined,
      force: true,
    },
    deps
  );
}

export async function cancelAutoSafExport(
  gameId: number,
  deps: AutoSafExportDeps = defaultAutoSafExportDeps
): Promise<boolean> {
  const existing = getAutoExportJobForGame(gameId, deps);
  if (!existing) {
    return false;
  }
  if (existing.status === "pending") {
    updateAutoExportJob(
      gameId,
      {
        status: "cancelled",
        errorCode: "CANCELLED",
        errorMessage: "Auto-export cancelled. Game remains installed in app-private storage.",
      },
      deps
    );
    return true;
  }
  if (existing.downloadId && deps.isNativeAndroid()) {
    const res = await deps.cancelDownload(existing.downloadId);
    return Boolean(res.cancelled);
  }
  return false;
}

export function resetAutoSafExportStateForTests(): void {
  inFlightGameExports.clear();
  listeners.clear();
}
