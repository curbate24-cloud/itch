import type { Cave } from "common/butlerd/messages";
import type { AutoSafExportJob } from "./auto-saf-export";
import type { SafDeleteDirectoryResult } from "./native-bridge";

export type ExportedCopyState =
  | "none"
  | "pending"
  | "exporting"
  | "completed"
  | "failed"
  | "cancelled"
  | "invalid_or_revoked";

export interface ManageCopiesSummary {
  internal: {
    folder: string;
    sizeBytes: number;
    present: boolean;
  };
  exported: {
    state: ExportedCopyState;
    destinationLabel: string | null;
    folderName: string | null;
    treeUri: string | null;
    fileCount: number | null;
    totalSizeBytes: number | null;
    errorMessage: string | null;
    canExportOrRetry: boolean;
    canRemoveExport: boolean;
  };
  preferredLaunchSource: "saf" | "internal" | "none";
}

export interface SafVerificationSnapshot {
  checked: boolean;
  ok: boolean;
  hasHtmlEntry: boolean;
  fileCount: number;
  totalSizeBytes: number;
  errorMessage: string | null;
}

export function deriveManageCopiesSummary(params: {
  cave: Cave;
  exportJob: AutoSafExportJob | null;
  safCheck?: SafVerificationSnapshot | null;
}): ManageCopiesSummary {
  const { cave, exportJob, safCheck } = params;
  const internalFolder = cave.installInfo?.installFolder?.trim() || "";
  const internalSize = cave.installInfo?.installedSize ?? 0;
  const internalPresent = Boolean(internalFolder);

  if (!exportJob) {
    return {
      internal: {
        folder: internalFolder,
        sizeBytes: internalSize,
        present: internalPresent,
      },
      exported: {
        state: "none",
        destinationLabel: null,
        folderName: null,
        treeUri: null,
        fileCount: null,
        totalSizeBytes: null,
        errorMessage: null,
        canExportOrRetry: internalPresent,
        canRemoveExport: false,
      },
      preferredLaunchSource: internalPresent ? "internal" : "none",
    };
  }

  let state: ExportedCopyState = exportJob.status;
  let errorMessage = exportJob.errorMessage;
  let fileCount: number | null = exportJob.filesCompleted || null;
  let totalSizeBytes: number | null = exportJob.totalBytes || null;

  if (exportJob.status === "completed" && safCheck?.checked) {
    if (!safCheck.ok || safCheck.fileCount === 0) {
      state = "invalid_or_revoked";
      errorMessage =
        safCheck.errorMessage ||
        "Exported folder is missing or SAF permission was revoked.";
      fileCount = 0;
      totalSizeBytes = 0;
    } else {
      fileCount = safCheck.fileCount;
      totalSizeBytes = safCheck.totalSizeBytes;
      errorMessage = null;
    }
  }

  const safReadyForLaunch =
    state === "completed" &&
    (!safCheck?.checked || (safCheck.ok && safCheck.hasHtmlEntry));

  return {
    internal: {
      folder: internalFolder,
      sizeBytes: internalSize,
      present: internalPresent,
    },
    exported: {
      state,
      destinationLabel: exportJob.destinationLabel || null,
      folderName: exportJob.folderName || null,
      treeUri: exportJob.treeUri || null,
      fileCount,
      totalSizeBytes,
      errorMessage: errorMessage ?? null,
      canExportOrRetry:
        internalPresent &&
        state !== "exporting" &&
        state !== "pending",
      canRemoveExport: Boolean(
        exportJob.treeUri &&
          exportJob.folderName &&
          state !== "exporting" &&
          state !== "pending"
      ),
    },
    preferredLaunchSource: safReadyForLaunch
      ? "saf"
      : internalPresent
      ? "internal"
      : "none",
  };
}

export interface RemoveExportedCopyDeps {
  deleteExportedDirectory: (
    treeUri: string,
    folderName: string
  ) => Promise<SafDeleteDirectoryResult>;
  clearJob: (gameId: number) => void;
}

/**
 * Removes ONLY the exported SAF copy and clears its tracking metadata.
 * Never invokes Butler's Uninstall.Perform and never deletes the verified
 * app-private installation.
 */
export async function removeExportedCopyOnly(
  params: {
    gameId: number;
    treeUri: string;
    folderName: string;
  },
  deps: RemoveExportedCopyDeps
): Promise<{ ok: boolean; errorMessage: string | null }> {
  const { gameId, treeUri, folderName } = params;
  if (!treeUri || !folderName) {
    return {
      ok: false,
      errorMessage: "Exported folder reference is missing.",
    };
  }
  try {
    const res = await deps.deleteExportedDirectory(treeUri, folderName);
    if (!res.ok) {
      return {
        ok: false,
        errorMessage:
          res.errorMessage || "Could not remove the exported SAF folder.",
      };
    }
    deps.clearJob(gameId);
    return { ok: true, errorMessage: null };
  } catch (err: any) {
    return {
      ok: false,
      errorMessage:
        err?.message || "Failed while removing the exported SAF folder.",
    };
  }
}

export function formatExportedCopyStateLabel(state: ExportedCopyState): string {
  switch (state) {
    case "completed":
      return "Exported & accessible";
    case "exporting":
      return "Exporting...";
    case "pending":
      return "Queued for export";
    case "failed":
      return "Export failed";
    case "cancelled":
      return "Export cancelled";
    case "invalid_or_revoked":
      return "Unavailable or permission revoked";
    case "none":
    default:
      return "Not exported";
  }
}
