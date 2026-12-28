import { actions } from "common/actions";
import { fileSize } from "common/format/filesize";
import React, { useCallback, useEffect, useState } from "react";
import Button from "renderer/basics/Button";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import UpstreamDownloadsPage from "renderer/pages/DownloadsPage";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import {
  downloads,
  type AndroidDownloadSnapshot,
  type AndroidStorageInfo,
} from "web/bridge";
import { isAndroidNative } from "web/native-bridge";

const DownloadsPage = (props: MeatProps) => {
  const dispatch = useAppDispatch();
  const checkingUpdates = useAppSelector((rs) => rs.gameUpdates.checking);
  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [exportsList, setExportsList] = useState<AndroidDownloadSnapshot[]>([]);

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
    } catch {
      // Leave previous snapshot intact if native probe is temporarily busy.
    }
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
            {storageInfo ? (
              <span className="android-muted">
                App storage free: {fileSize(storageInfo.availableBytes)}
              </span>
            ) : null}
          </div>

          {exportsList.length > 0 ? (
            <div className="android-exports-list">
              <div className="android-panel-header">
                <strong>SAF Exports ({exportsList.length})</strong>
                <Button icon="delete" onClick={() => void handleClearExports()}>
                  Clear finished
                </Button>
              </div>
              {exportsList.map((item) => (
                <div key={item.downloadId} className="android-file-row">
                  <div className="android-upload-info">
                    <div className="android-upload-name">
                      {item.displayName} ({item.phase})
                    </div>
                    <div className="android-muted">
                      {item.errorMessage
                        ? item.errorMessage
                        : `${fileSize(item.bytesTransferred)} / ${fileSize(
                            item.totalBytes
                          )}${item.sha256 ? ` · SHA-256 ${item.sha256.slice(0, 12)}…` : ""}`}
                    </div>
                  </div>
                  {item.phase === "exporting" || item.phase === "verifying" ? (
                    <Button
                      icon="cross"
                      onClick={() => void downloads.cancel(item.downloadId)}
                    >
                      Cancel
                    </Button>
                  ) : null}
                </div>
              ))}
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
