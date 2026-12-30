import { actions } from "common/actions";
import { fileSize } from "common/format/filesize";
import type { ModalWidgetProps } from "common/modals";
import type { ManageCaveParams, ManageCaveResponse } from "common/modals/types";
import type { Store } from "common/types";
import React, { useCallback, useEffect, useMemo, useState } from "react";
import { useStore } from "react-redux";
import Button from "renderer/basics/Button";
import { useAppDispatch } from "renderer/hooks/redux";
import UpstreamManageCave from "renderer/modal-widgets/ManageCave";
import {
  APP_PRIVATE_DESTINATION_ID,
  clearAutoExportJob,
  enqueueAutoSafExport,
  getAutoExportJobForGame,
  getPreferredInstallDestination,
  runAutoSafExportForGame,
  subscribeAutoExportJobs,
  type AutoSafExportJob,
} from "./auto-saf-export";
import { saf } from "./bridge";
import { isHtmlUpload, resolveHtmlEntryPoint } from "./html-game";
import {
  deriveManageCopiesSummary,
  formatExportedCopyStateLabel,
  removeExportedCopyOnly,
  type SafVerificationSnapshot,
} from "./manage-cave-model";
import { isAndroidNative } from "./native-bridge";
import { launchAndroidCave } from "./reactors/dialogs";
import { getDefaultSafLocation, isValidSafContentUri } from "./saf-locations";

type Props = ModalWidgetProps<ManageCaveParams, ManageCaveResponse>;

/**
 * Android wrapper around the unmodified upstream `ManageCave` modal.
 * Preserves the exact original desktop modal layout, buttons, build info,
 * launch settings, reinstall, and uninstall actions, while surfacing both
 * installed copies (app-private Butler install + exported SAF copy) with
 * independent management actions on native Android.
 */
const AndroidManageCave = (props: Props) => {
  const { modal } = props;
  const { cave } = modal.widgetParams;
  const gameId = cave.game?.id ?? 0;
  const dispatch = useAppDispatch();
  const store = useStore() as unknown as Store;
  const nativeAndroid = isAndroidNative();

  const [exportJob, setExportJob] = useState<AutoSafExportJob | null>(() =>
    gameId > 0 ? getAutoExportJobForGame(gameId) : null
  );
  const [safCheck, setSafCheck] = useState<SafVerificationSnapshot | null>(null);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<string | null>(null);

  useEffect(() => {
    if (!nativeAndroid || gameId <= 0) return;
    setExportJob(getAutoExportJobForGame(gameId));
    return subscribeAutoExportJobs(() => {
      setExportJob(getAutoExportJobForGame(gameId));
    });
  }, [nativeAndroid, gameId]);

  const verifySafCopy = useCallback(
    async (job: AutoSafExportJob | null) => {
      if (!nativeAndroid || !job || job.status !== "completed") {
        setSafCheck(null);
        return;
      }
      try {
        const listed = await saf.listExportedFiles(job.treeUri, job.folderName);
        if (!listed.ok) {
          setSafCheck({
            checked: true,
            ok: false,
            hasHtmlEntry: false,
            fileCount: 0,
            totalSizeBytes: 0,
            errorMessage:
              listed.errorMessage ||
              "Could not verify exported SAF folder.",
          });
          return;
        }
        const entry = resolveHtmlEntryPoint(listed.files);
        setSafCheck({
          checked: true,
          ok: true,
          hasHtmlEntry: Boolean(entry),
          fileCount: listed.files.length,
          totalSizeBytes: listed.totalSizeBytes,
          errorMessage: null,
        });
      } catch (err: any) {
        setSafCheck({
          checked: true,
          ok: false,
          hasHtmlEntry: false,
          fileCount: 0,
          totalSizeBytes: 0,
          errorMessage:
            err?.message || "SAF access permission may have been revoked.",
        });
      }
    },
    [nativeAndroid]
  );

  useEffect(() => {
    void verifySafCopy(exportJob);
  }, [exportJob, verifySafCopy]);

  const summary = useMemo(
    () =>
      deriveManageCopiesSummary({
        cave,
        exportJob,
        safCheck,
      }),
    [cave, exportJob, safCheck]
  );

  const handleExportOrRetry = useCallback(async () => {
    if (!nativeAndroid || busy) return;
    setBusy(true);
    setFeedback(null);
    try {
      let treeUri = exportJob?.treeUri || null;
      let destLabel = exportJob?.destinationLabel || "Export folder";
      if (!treeUri) {
        const preferred = getPreferredInstallDestination();
        if (
          preferred !== APP_PRIVATE_DESTINATION_ID &&
          isValidSafContentUri(preferred)
        ) {
          treeUri = preferred;
          const def = await getDefaultSafLocation();
          if (def && def.uri === preferred && def.displayName) {
            destLabel = def.displayName;
          }
        } else {
          const def = await getDefaultSafLocation();
          if (def?.uri) {
            treeUri = def.uri;
            destLabel = def.displayName || destLabel;
          }
        }
      }
      if (!treeUri) {
        setFeedback(
          "No valid SAF export folder is selected. Add one in Install Locations first."
        );
        return;
      }
      enqueueAutoSafExport({
        gameId,
        gameTitle: cave.game?.title || "Game",
        caveId: cave.id,
        treeUri,
        destinationLabel: destLabel,
        duplicatePolicy: "skip",
      });
      await runAutoSafExportForGame(gameId, {
        caveId: cave.id,
        force: true,
      });
      const latest = getAutoExportJobForGame(gameId);
      setExportJob(latest);
      await verifySafCopy(latest);
      setFeedback("Export refreshed.");
    } catch (err: any) {
      setFeedback(err?.message || "Could not export game to SAF folder.");
    } finally {
      setBusy(false);
    }
  }, [nativeAndroid, busy, exportJob, gameId, cave, verifySafCopy]);

  const handleRemoveExport = useCallback(async () => {
    if (!nativeAndroid || busy || !exportJob) return;
    setBusy(true);
    setFeedback(null);
    try {
      const res = await removeExportedCopyOnly(
        {
          gameId,
          treeUri: exportJob.treeUri,
          folderName: exportJob.folderName,
        },
        {
          deleteExportedDirectory: (uri, folder) =>
            saf.deleteExportedDirectory(uri, folder),
          clearJob: (id) => clearAutoExportJob(id),
        }
      );
      if (!res.ok) {
        setFeedback(res.errorMessage || "Could not remove exported copy.");
        return;
      }
      setExportJob(null);
      setSafCheck(null);
      setFeedback(
        "Exported SAF copy removed. App-private Butler installation was kept."
      );
    } finally {
      setBusy(false);
    }
  }, [nativeAndroid, busy, exportJob, gameId]);

  const handleLaunch = useCallback(async () => {
    if (!nativeAndroid || busy) return;
    setBusy(true);
    setFeedback(null);
    try {
      const res = await launchAndroidCave(store, cave);
      if (res.launched) {
        dispatch(actions.closeModal({ wind: modal.wind, id: modal.id }));
      }
    } finally {
      setBusy(false);
    }
  }, [nativeAndroid, busy, store, cave, dispatch, modal.wind, modal.id]);

  if (!nativeAndroid) {
    return <UpstreamManageCave {...props} />;
  }

  const canLaunchHtml = isHtmlUpload(cave.upload);
  const exportedStatusClass =
    summary.exported.state === "completed"
      ? "android-manage-copy-status ok"
      : summary.exported.state === "failed" ||
        summary.exported.state === "invalid_or_revoked"
      ? "android-manage-copy-status error"
      : "android-manage-copy-status";

  return (
    <>
      <UpstreamManageCave {...props} />
      <div className="android-manage-copies" aria-label="Android installed copies">
        <div className="android-manage-copy-card">
          <div className="android-manage-copy-header">
            <span>App-private Butler install</span>
            <span className="android-manage-copy-status ok">
              {summary.internal.present ? "Available" : "Missing"}
            </span>
          </div>
          <div className="android-manage-copy-meta">
            {summary.internal.folder || "Unknown path"}
            {summary.internal.sizeBytes > 0
              ? ` · ${fileSize(summary.internal.sizeBytes)}`
              : ""}
          </div>
          {canLaunchHtml && summary.preferredLaunchSource !== "none" ? (
            <div className="android-manage-copy-actions">
              <Button
                primary
                icon="play"
                disabled={busy}
                onClick={handleLaunch}
              >
                {summary.preferredLaunchSource === "saf"
                  ? "Play (from exported copy)"
                  : "Play (app-private copy)"}
              </Button>
            </div>
          ) : null}
        </div>

        <div className="android-manage-copy-card">
          <div className="android-manage-copy-header">
            <span>Exported SAF copy</span>
            <span className={exportedStatusClass}>
              {formatExportedCopyStateLabel(summary.exported.state)}
            </span>
          </div>
          <div className="android-manage-copy-meta">
            {summary.exported.destinationLabel
              ? `${summary.exported.destinationLabel} / ${summary.exported.folderName}`
              : "Not yet exported to a user-selected SAF folder."}
            {summary.exported.totalSizeBytes
              ? ` · ${fileSize(summary.exported.totalSizeBytes)}`
              : ""}
            {typeof summary.exported.fileCount === "number" &&
            summary.exported.fileCount > 0
              ? ` · ${summary.exported.fileCount} files`
              : ""}
          </div>
          {summary.exported.errorMessage ? (
            <div className="android-manage-copy-status error">
              {summary.exported.errorMessage}
            </div>
          ) : null}
          <div className="android-manage-copy-actions">
            {summary.exported.canExportOrRetry ? (
              <Button
                icon="folder-open"
                disabled={busy}
                onClick={handleExportOrRetry}
              >
                {summary.exported.state === "none"
                  ? "Export to SAF folder"
                  : "Retry / Sync export"}
              </Button>
            ) : null}
            {summary.exported.canRemoveExport ? (
              <Button
                icon="delete"
                disabled={busy}
                onClick={handleRemoveExport}
              >
                Remove exported copy
              </Button>
            ) : null}
          </div>
        </div>

        {feedback ? (
          <div className="android-manage-copy-meta">{feedback}</div>
        ) : null}
      </div>
    </>
  );
};

export default AndroidManageCave;
