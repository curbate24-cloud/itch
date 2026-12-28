import { actions } from "common/actions";
import { fileSize } from "common/format/filesize";
import React, { useCallback, useEffect, useState } from "react";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import UpstreamDownloadsPage from "renderer/pages/DownloadsPage";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import {
  downloads,
  type AndroidDownloadSnapshot,
  type AndroidStorageInfo,
} from "web/bridge";
import {
  applyDownloadSnapshotToAutoExportJob,
  cancelAutoSafExport,
  clearAutoExportJob,
  clearFinishedAutoExportJobs,
  getAutoExportJobs,
  retryAutoSafExport,
  subscribeAutoExportJobs,
  type AutoSafExportJob,
} from "web/auto-saf-export";
import { isAndroidNative } from "web/native-bridge";

/**
 * Restores the official upstream `DownloadsPage` as the primary queue experience,
 * adding a compact Android storage/update toolbar and keeping secondary SAF
 * exports tucked inside a collapsible drawer.
 */
const DownloadsPage = (props: MeatProps) => {
  const dispatch = useAppDispatch();
  const checkingUpdates = useAppSelector((rs) => rs.gameUpdates.checking);
  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [exportsList, setExportsList] = useState<AndroidDownloadSnapshot[]>([]);
  const [autoExports, setAutoExports] = useState<AutoSafExportJob[]>(() =>
    getAutoExportJobs()
  );
  const [exportsOpen, setExportsOpen] = useState(false);

  const refreshNativeStatus = useCallback(async () => {
    if (!isAndroidNative()) {
      return;
    }
    try {
      const [info, list] = await Promise.all([
        downloads.storageInfo(),
        downloads.list(),
      ]);
      setStorageInfo(info);
      setExportsList(list);
      if (
        list.some(
          (item) => item.phase === "exporting" || item.phase === "verifying"
        )
      ) {
        setExportsOpen(true);
      }
    } catch {
      // Leave previous snapshot intact if native probe is temporarily busy.
    }
  }, []);

  useEffect(() => {
    return subscribeAutoExportJobs(setAutoExports);
  }, []);

  useEffect(() => {
    if (!isAndroidNative()) {
      return;
    }
    void refreshNativeStatus();
    let active = true;
    let handle: { remove: () => Promise<void> } | null = null;
    downloads
      .addProgressListener((snapshot) => {
        if (!active) return;
        applyDownloadSnapshotToAutoExportJob(snapshot);
        if (snapshot.phase === "exporting" || snapshot.phase === "verifying") {
          setExportsOpen(true);
        }
        setExportsList((prev) => {
          const next = prev.filter(
            (item) => item.downloadId !== snapshot.downloadId
          );
          next.unshift(snapshot);
          return next;
        });
      })
      .then((h) => {
        handle = h;
      })
      .catch(() => {});
    return () => {
      active = false;
      handle?.remove().catch(() => {});
    };
  }, [refreshNativeStatus]);

  const handleClearExports = useCallback(async () => {
    if (!isAndroidNative()) return;
    await downloads.clearFinished();
    await refreshNativeStatus();
  }, [refreshNativeStatus]);

  const activeExportCount = exportsList.filter(
    (item) => item.phase === "exporting" || item.phase === "verifying"
  ).length;

  return (
    <div className="android-downloads-wrapper">
      {isAndroidNative() ? (
        <div className="android-downloads-bar">
          <div className="android-downloads-bar-actions">
            <Button
              icon="repeat"
              disabled={checkingUpdates}
              onClick={() => dispatch(actions.checkForGameUpdates({}))}
            >
              {checkingUpdates ? "Checking updates…" : "Check for updates"}
            </Button>
            <Button
              icon="folder-open"
              onClick={() =>
                dispatch(
                  actions.navigate({
                    wind: "root",
                    url: "itch://locations",
                  })
                )
              }
            >
              Install locations
            </Button>
            {storageInfo ? (
              <span className="android-muted">
                Free space:{" "}
                <strong>{fileSize(storageInfo.availableBytes)}</strong>
                {storageInfo.totalBytes > 0
                  ? ` / ${fileSize(storageInfo.totalBytes)}`
                  : ""}
              </span>
            ) : null}
          </div>

          {autoExports.length > 0 ? (
            <div className="android-exports-list">
              <div className="android-panel-header">
                <strong>
                  <Icon icon="folder-open" /> Automatic folder exports (
                  {autoExports.length})
                </strong>
                {autoExports.some(
                  (j) =>
                    j.status === "completed" ||
                    j.status === "failed" ||
                    j.status === "cancelled"
                ) ? (
                  <Button
                    icon="delete"
                    onClick={() => clearFinishedAutoExportJobs()}
                  >
                    Clear finished
                  </Button>
                ) : null}
              </div>
              {autoExports.map((job) => {
                const pct =
                  job.totalFiles > 0
                    ? Math.max(
                        0,
                        Math.min(
                          100,
                          Math.round((job.filesCompleted / job.totalFiles) * 100)
                        )
                      )
                    : 0;
                return (
                  <div key={job.gameId} className="android-location-card">
                    <div className="android-file-row">
                      <div className="android-upload-info">
                        <div className="android-upload-name-wrap">
                          {job.gameTitle} → {job.destinationLabel}/
                          {job.folderName}
                        </div>
                        <div className="android-muted">
                          {job.errorMessage
                            ? job.errorMessage
                            : job.status === "pending"
                            ? "Waiting for download & verification to finish"
                            : `${job.filesCompleted} / ${job.totalFiles} files${
                                job.currentFile ? ` · ${job.currentFile}` : ""
                              }`}
                        </div>
                      </div>
                      <span
                        className={`android-status-badge${
                          job.status === "completed"
                            ? " installed"
                            : job.status === "failed"
                            ? " error"
                            : ""
                        }`}
                      >
                        {job.status}
                      </span>
                      {job.status === "exporting" ||
                      job.status === "pending" ? (
                        <Button
                          icon="cross"
                          onClick={() => void cancelAutoSafExport(job.gameId)}
                        >
                          Cancel
                        </Button>
                      ) : null}
                      {job.status === "failed" || job.status === "cancelled" ? (
                        <>
                          <Button
                            primary
                            icon="repeat"
                            onClick={() => void retryAutoSafExport(job.gameId)}
                          >
                            Retry export
                          </Button>
                          <Button
                            icon="cross"
                            onClick={() => clearAutoExportJob(job.gameId)}
                          >
                            Dismiss
                          </Button>
                        </>
                      ) : null}
                    </div>
                    {job.status === "exporting" ? (
                      <div className="android-progress-track">
                        <div
                          className="android-progress-fill"
                          style={{ width: `${pct}%` }}
                        />
                      </div>
                    ) : null}
                  </div>
                );
              })}
            </div>
          ) : null}

          {exportsList.length > 0 ? (
            <div className="android-secondary-exports">
              <button
                type="button"
                className="android-collapsible-toggle compact"
                aria-expanded={exportsOpen}
                onClick={() => setExportsOpen((prev) => !prev)}
              >
                <span>
                  <Icon icon="folder-open" /> Optional SAF file exports (
                  {exportsList.length}
                  {activeExportCount > 0
                    ? ` · ${activeExportCount} active`
                    : ""}
                  )
                </span>
                <Icon
                  icon={exportsOpen ? "triangle-down" : "triangle-right"}
                />
              </button>

              {exportsOpen ? (
                <div className="android-exports-list">
                  <div className="android-panel-header">
                    <span className="android-muted">
                      Copies exported from app-private Butler storage
                    </span>
                    <Button
                      icon="delete"
                      onClick={() => void handleClearExports()}
                    >
                      Clear finished
                    </Button>
                  </div>
                  {exportsList.map((item) => {
                    const pct = Math.max(
                      0,
                      Math.min(100, Math.round((item.progress || 0) * 100))
                    );
                    return (
                      <div
                        key={item.downloadId}
                        className="android-location-card"
                      >
                        <div className="android-file-row">
                          <div className="android-upload-info">
                            <div className="android-upload-name-wrap">
                              {item.displayName}
                            </div>
                            <div className="android-muted">
                              {item.errorMessage
                                ? item.errorMessage
                                : `${fileSize(
                                    item.bytesTransferred
                                  )} / ${fileSize(item.totalBytes)}${
                                    item.sha256
                                      ? ` · SHA-256 ${item.sha256.slice(
                                          0,
                                          12
                                        )}…`
                                      : ""
                                  }`}
                            </div>
                          </div>
                          <span
                            className={`android-status-badge${
                              item.phase === "completed"
                                ? " installed"
                                : item.phase === "failed"
                                ? " error"
                                : ""
                            }`}
                          >
                            {item.phase}
                          </span>
                          {item.phase === "exporting" ||
                          item.phase === "verifying" ? (
                            <Button
                              icon="cross"
                              onClick={() =>
                                void downloads.cancel(item.downloadId)
                              }
                            >
                              Cancel
                            </Button>
                          ) : null}
                        </div>
                        {item.phase === "exporting" ||
                        item.phase === "verifying" ? (
                          <div className="android-progress-track">
                            <div
                              className="android-progress-fill"
                              style={{ width: `${pct}%` }}
                            />
                          </div>
                        ) : null}
                      </div>
                    );
                  })}
                </div>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}
      <div className="android-downloads-upstream">
        <UpstreamDownloadsPage {...props} />
      </div>
    </div>
  );
};

export default DownloadsPage;
