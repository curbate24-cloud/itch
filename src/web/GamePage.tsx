import { actions } from "common/actions";
import type {
  Cave,
  CaveSummary,
  Download,
  Game,
  GameUpdate,
  InstallGetUploadsResult,
  Upload,
} from "common/butlerd/messages";
import { fileSize } from "common/format/filesize";
import { formatUploadTitle } from "common/format/upload";
import {
  getFinishedDownloads,
  getPendingForGame,
} from "common/getters/downloads";
import { ambientTab } from "common/util/navigation";
import React, { useCallback, useEffect, useMemo, useState } from "react";
import Button from "renderer/basics/Button";
import Cover from "renderer/basics/Cover";
import ErrorState from "renderer/basics/ErrorState";
import Icon from "renderer/basics/Icon";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { dispatchTabPageUpdate } from "renderer/helpers/tab-utils";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import {
  butlerd,
  downloads,
  type AndroidDownloadSnapshot,
  type AndroidInstalledFile,
  type AndroidStorageInfo,
} from "web/bridge";
import { isAndroidNative } from "web/native-bridge";
import {
  addSafLocation,
  getDefaultSafLocation,
  type SafLocationEntry,
} from "web/saf-locations";
import { getAuthEpoch, isEpochCurrent } from "web/session-lifecycle";

export function formatUploadPlatformTags(upload: Upload): string[] {
  const tags: string[] = [];
  if (upload.filename?.toLowerCase().endsWith(".apk")) tags.push("APK");
  if (upload.platforms?.windows) tags.push("Windows");
  if (upload.platforms?.linux) tags.push("Linux");
  if (upload.platforms?.osx) tags.push("macOS");
  if (tags.length === 0) tags.push("Other");
  return tags;
}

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

function basename(relativePath: string): string {
  const idx = relativePath.lastIndexOf("/");
  return idx >= 0 ? relativePath.slice(idx + 1) : relativePath;
}

const AndroidGameView = ({ gameId }: { gameId: number }) => {
  const tab = useTab();
  const dispatch = useAppDispatch();
  const profileId = useAppSelector((rs) => rs.profile.profile?.id ?? 0);
  const store = useMemo(
    () => ({ getState: () => ({} as any), dispatch } as any),
    [dispatch]
  );

  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<Error | null>(null);
  const [game, setGame] = useState<Game | null>(null);
  const [uploads, setUploads] = useState<Upload[]>([]);
  const [incompatibleUploads, setIncompatibleUploads] = useState<Upload[]>([]);
  const [selectedUploadId, setSelectedUploadId] = useState<number | undefined>(
    undefined
  );
  const [queueBusy, setQueueBusy] = useState(false);

  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [safFolder, setSafFolder] = useState<SafLocationEntry | null>(null);
  const [installedFiles, setInstalledFiles] = useState<AndroidInstalledFile[]>(
    []
  );
  const [loadingFiles, setLoadingFiles] = useState(false);
  const [exportError, setExportError] = useState<string | null>(null);
  const [activeExport, setActiveExport] =
    useState<AndroidDownloadSnapshot | null>(null);

  const pendingDownloads = useAppSelector((rs) =>
    getPendingForGame(rs.downloads, gameId)
  );
  const activeDownload: Download | undefined = pendingDownloads[0];
  const activeProgress = useAppSelector((rs) =>
    activeDownload ? rs.downloads.progresses[activeDownload.id] : undefined
  );
  const lastFinishedForGame = useAppSelector((rs) =>
    getFinishedDownloads(rs.downloads).find(
      (d) => d.game && +d.game.id === +gameId
    )
  );

  const installedCave: CaveSummary | undefined = useAppSelector((rs) => {
    const ids = rs.commons.caveIdsByGameId[String(gameId)] ?? [];
    for (const id of ids) {
      const cave = rs.commons.caves[id];
      if (cave) {
        return cave;
      }
    }
    return undefined;
  });

  const availableUpdate: GameUpdate | undefined = useAppSelector((rs) =>
    installedCave ? rs.gameUpdates.updates[installedCave.id] : undefined
  );

  const refreshInstalledFiles = useCallback(
    async (cave: CaveSummary, storageHint?: AndroidStorageInfo | null) => {
      setLoadingFiles(true);
      setExportError(null);
      try {
        const [storage, caveRes] = await Promise.all([
          storageHint
            ? Promise.resolve(storageHint)
            : downloads.storageInfo(),
          butlerd.rcall(store, console as any, "Fetch.Cave", {
            caveId: cave.id,
          }) as Promise<{ cave?: Cave }>,
        ]);
        if (!storageHint) {
          setStorageInfo(storage);
        }
        const subdir = getRelativeInstallSubdir(
          caveRes?.cave?.installInfo?.installFolder,
          storage.installsPath
        );
        if (!subdir) {
          setInstalledFiles([]);
          setExportError(
            "Could not map installed game folder inside app-private storage."
          );
          return;
        }
        const listed = await downloads.listInstalledFiles(subdir);
        if (!listed.ok) {
          setInstalledFiles([]);
          setExportError(
            listed.errorMessage || "Failed listing installed files."
          );
          return;
        }
        setInstalledFiles(listed.files);
      } catch (err: any) {
        setExportError(err?.message || "Failed reading installed files.");
      } finally {
        setLoadingFiles(false);
      }
    },
    [store]
  );

  useEffect(() => {
    let cancelled = false;
    const epoch = getAuthEpoch();

    async function load() {
      setLoading(true);
      setError(null);
      if (!isAndroidNative()) {
        setError(
          new Error(
            "Native Butler downloads are only available inside the Android app."
          )
        );
        setLoading(false);
        return;
      }

      try {
        const [gameRes, storageRes, defaultSaf] = await Promise.all([
          butlerd.rcall(store, console as any, "Fetch.Game", { gameId }),
          downloads.storageInfo().catch(() => null),
          getDefaultSafLocation().catch(() => null),
        ]);
        if (cancelled || !isEpochCurrent(epoch)) return;
        if (storageRes) {
          setStorageInfo(storageRes);
        }
        if (defaultSaf) {
          setSafFolder(defaultSaf);
        }

        const loadedGame = gameRes?.game as Game | undefined;
        if (!loadedGame) {
          throw new Error("Game metadata could not be loaded.");
        }
        setGame(loadedGame);
        dispatchTabPageUpdate({ tab, dispatch }, { label: loadedGame.title });

        const uploadsRes = (await butlerd.rcall(
          store,
          console as any,
          "Install.GetUploads",
          {
            gameId: loadedGame.id,
            ...(profileId > 0 ? { profileId } : {}),
          }
        )) as InstallGetUploadsResult;
        if (cancelled || !isEpochCurrent(epoch)) return;
        const compat = Array.isArray(uploadsRes?.uploads)
          ? uploadsRes.uploads
          : [];
        const incompat = Array.isArray(uploadsRes?.incompatibleUploads)
          ? uploadsRes.incompatibleUploads
          : [];
        setUploads(compat);
        setIncompatibleUploads(incompat);
        const first = compat[0] ?? incompat[0];
        if (first) {
          setSelectedUploadId(first.id);
        }
      } catch (err: any) {
        if (!cancelled && isEpochCurrent(epoch)) {
          setError(
            err instanceof Error ? err : new Error(String(err?.message || err))
          );
        }
      } finally {
        if (!cancelled && isEpochCurrent(epoch)) {
          setLoading(false);
        }
      }
    }

    void load();
    return () => {
      cancelled = true;
    };
  }, [gameId, profileId]);

  useEffect(() => {
    if (!isAndroidNative() || !installedCave) {
      return;
    }
    void refreshInstalledFiles(installedCave, storageInfo);
  }, [installedCave?.id]);

  useEffect(() => {
    if (!isAndroidNative()) {
      return;
    }
    let handle: { remove: () => Promise<void> } | null = null;
    let active = true;
    downloads
      .addProgressListener((snapshot) => {
        if (!active) return;
        if (snapshot.downloadId.startsWith(`game-${gameId}-export-`)) {
          setActiveExport(snapshot);
        }
      })
      .then((h) => {
        handle = h;
      })
      .catch(() => {});
    return () => {
      active = false;
      handle?.remove().catch(() => {});
    };
  }, [gameId]);

  const allUploads = useMemo(
    () => [...uploads, ...incompatibleUploads],
    [uploads, incompatibleUploads]
  );

  const selectedUpload = useMemo(
    () => allUploads.find((u) => u.id === selectedUploadId),
    [allUploads, selectedUploadId]
  );

  const isDuplicateQueued = Boolean(activeDownload) || queueBusy;

  const handleInstall = useCallback(() => {
    if (!game || isDuplicateQueued || allUploads.length === 0) return;
    setQueueBusy(true);
    dispatch(
      actions.queueGameInstall({
        game,
        uploadId: selectedUploadId,
      })
    );
    window.setTimeout(() => setQueueBusy(false), 800);
  }, [dispatch, game, isDuplicateQueued, allUploads.length, selectedUploadId]);

  const handleUpdate = useCallback(() => {
    if (!availableUpdate || availableUpdate.choices.length === 0 || isDuplicateQueued) {
      return;
    }
    setQueueBusy(true);
    dispatch(
      actions.queueGameUpdate({
        update: availableUpdate,
        choice: availableUpdate.choices[0],
      })
    );
    window.setTimeout(() => setQueueBusy(false), 800);
  }, [dispatch, availableUpdate, isDuplicateQueued]);

  const handleChooseSafFolder = useCallback(async () => {
    setExportError(null);
    const result = await addSafLocation();
    if (result.status === "cancelled") {
      return;
    }
    if (result.status === "error") {
      setExportError(result.message);
      return;
    }
    setSafFolder(result.directory);
    dispatch(actions.installLocationsChanged({}));
    if (installedCave) {
      await refreshInstalledFiles(installedCave, storageInfo);
    }
  }, [dispatch, installedCave, refreshInstalledFiles, storageInfo]);

  const handleExportFile = useCallback(
    async (file: AndroidInstalledFile) => {
      if (!safFolder?.uri) return;
      setExportError(null);
      const downloadId = `game-${gameId}-export-${Date.now()}`;
      try {
        const snapshot = await downloads.exportToSaf({
          downloadId,
          stagedRelativePath: file.relativePath,
          treeUri: safFolder.uri,
          destinationName: basename(file.relativePath),
          sourceKind: "installs",
        });
        setActiveExport(snapshot);
        if (snapshot.phase === "failed") {
          setExportError(
            snapshot.errorMessage ||
              `Export failed (${snapshot.errorCode || "ERROR"}).`
          );
        }
      } catch (err: any) {
        setExportError(err?.message || "Export failed.");
      }
    },
    [gameId, safFolder]
  );

  if (loading) {
    return (
      <Page>
        <div className="android-game-page android-game-loading">
          <LoadingCircle progress={-1} />
        </div>
      </Page>
    );
  }

  if (error || !game) {
    return <ErrorState error={error || new Error("Game not found.")} />;
  }

  const pct = activeProgress
    ? Math.max(0, Math.min(100, Math.round(activeProgress.progress * 100)))
    : 0;
  const freeBytes = storageInfo?.availableBytes ?? 0;
  const selectedSize = selectedUpload?.size ?? 0;
  const lowSpaceWarning =
    storageInfo !== null && selectedSize > 0 && freeBytes < selectedSize;

  return (
    <Page>
      <div className="android-game-page">
        <div className="android-view-eyebrow">
          <Icon icon="heart-filled" /> Library &amp; Install Management
        </div>

        <div className="android-game-hero">
          <div className="android-game-cover">
            <Cover
              hover={false}
              coverUrl={game.coverUrl}
              stillCoverUrl={game.stillCoverUrl}
              alt={game.title}
            />
          </div>
          <div className="android-game-meta">
            <h1 className="android-game-title">{game.title}</h1>
            {game.shortText ? (
              <p className="android-game-subtitle">{game.shortText}</p>
            ) : null}

            <div className="android-game-status-row">
              {installedCave ? (
                <span className="android-status-badge installed">
                  <Icon icon="checkmark" /> Installed (
                  {fileSize(installedCave.installedSize ?? 0)})
                </span>
              ) : (
                <span className="android-status-badge">Not installed</span>
              )}
              {availableUpdate ? (
                <span className="android-status-badge update">
                  <Icon icon="upload-to-cloud" /> Update available
                </span>
              ) : null}
            </div>

            <div className="android-game-actions">
              <Button
                primary
                icon="download"
                disabled={isDuplicateQueued || allUploads.length === 0}
                onClick={handleInstall}
              >
                {activeDownload
                  ? "Download in progress…"
                  : installedCave
                  ? "Download / Reinstall"
                  : "Download & Install"}
              </Button>

              {availableUpdate ? (
                <Button
                  icon="repeat"
                  disabled={isDuplicateQueued}
                  onClick={handleUpdate}
                >
                  Update
                </Button>
              ) : null}

              <Button
                icon="open"
                onClick={() =>
                  dispatch(actions.openInExternalBrowser({ url: game.url }))
                }
              >
                View Store Page
              </Button>
            </div>
          </div>
        </div>

        {/* Active download & extraction progress */}
        {activeDownload ? (
          <section className="android-panel android-panel-active">
            <div className="android-panel-header">
              <strong>
                {activeProgress?.stage || activeDownload.reason || "Downloading"}
              </strong>
              <span>{pct}%</span>
            </div>
            <div className="android-progress-track">
              <div
                className="android-progress-fill"
                style={{ width: `${pct}%` }}
              />
            </div>
            <div className="android-panel-row">
              <span className="android-muted">
                {activeProgress && activeProgress.bps > 0
                  ? `${fileSize(activeProgress.bps)}/s`
                  : "Verifying / preparing…"}
              </span>
              <div className="android-game-actions">
                <Button
                  icon="download"
                  onClick={() =>
                    dispatch(
                      actions.navigate({
                        wind: "root",
                        url: "itch://downloads",
                      })
                    )
                  }
                >
                  View queue
                </Button>
                <Button
                  icon="cross"
                  onClick={() =>
                    dispatch(actions.discardDownload({ id: activeDownload.id }))
                  }
                >
                  Cancel
                </Button>
              </div>
            </div>
          </section>
        ) : null}

        {/* Last completed or failed status */}
        {!activeDownload && lastFinishedForGame?.error ? (
          <section className="android-panel android-panel-error">
            <div className="android-panel-header">
              <strong>Last download failed</strong>
            </div>
            <p className="android-error-text">
              {lastFinishedForGame.errorMessage || lastFinishedForGame.error}
            </p>
            <div className="android-panel-row">
              <Button
                icon="repeat"
                onClick={() =>
                  dispatch(
                    actions.retryDownload({ id: lastFinishedForGame.id })
                  )
                }
              >
                Retry
              </Button>
            </div>
          </section>
        ) : null}

        {/* Desktop-style Install Plan / Upload Selection */}
        <section className="android-panel">
          <div className="android-panel-header">
            <strong>Choose upload to install</strong>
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
              Storage settings
            </Button>
          </div>

          {storageInfo ? (
            <div className="android-install-plan-box">
              <div className="android-plan-row">
                <span className="android-muted">Install destination</span>
                <span className="android-plan-val">
                  App-private Butler storage
                </span>
              </div>
              <div className="android-plan-row">
                <span className="android-muted">Available space</span>
                <span className="android-plan-val">{fileSize(freeBytes)}</span>
              </div>
              {selectedSize > 0 ? (
                <div className="android-plan-row">
                  <span className="android-muted">Download size</span>
                  <span className="android-plan-val">
                    {fileSize(selectedSize)}
                  </span>
                </div>
              ) : null}
              {lowSpaceWarning ? (
                <p className="android-error-text">
                  Free space appears smaller than the selected upload archive.
                </p>
              ) : null}
            </div>
          ) : null}

          {allUploads.length === 0 ? (
            <p className="android-muted">
              No downloadable uploads were returned for this game.
            </p>
          ) : (
            <div className="android-upload-list">
              {allUploads.map((upload) => {
                const selected = upload.id === selectedUploadId;
                const tags = formatUploadPlatformTags(upload);
                return (
                  <label
                    key={upload.id}
                    className={`android-upload-item${selected ? " selected" : ""}`}
                  >
                    <input
                      type="radio"
                      name="android-upload"
                      checked={selected}
                      disabled={isDuplicateQueued}
                      onChange={() => setSelectedUploadId(upload.id)}
                    />
                    <div className="android-upload-info">
                      <div className="android-upload-name-wrap">
                        {formatUploadTitle(upload)}
                      </div>
                      <div className="android-status-tags">
                        {tags.map((tag) => (
                          <span key={tag} className="android-platform-tag">
                            {tag}
                          </span>
                        ))}
                        <span className="android-muted">
                          {fileSize(upload.size || 0)}
                        </span>
                      </div>
                    </div>
                  </label>
                );
              })}
            </div>
          )}

          <p className="android-note">
            Butler downloads, extracts, and verifies files inside app-private
            POSIX storage. Windows, Linux, and macOS binaries cannot execute on
            Android, and direct APK installation is not enabled in this build.
          </p>
        </section>

        {/* Installed Files & SAF Export */}
        {installedCave ? (
          <section className="android-panel">
            <div className="android-panel-header">
              <strong>Installed files &amp; SAF export</strong>
              <Button
                icon="folder-open"
                disabled={loadingFiles}
                onClick={() => void handleChooseSafFolder()}
              >
                {safFolder ? "Change SAF folder" : "Choose SAF folder"}
              </Button>
            </div>

            {safFolder ? (
              <div className="android-muted">
                Export destination: <strong>{safFolder.displayName}</strong>
                {safFolder.isDefault ? " (default)" : ""}
              </div>
            ) : (
              <p className="android-muted">
                Select a persisted Android folder (SAF) to copy verified
                installed files out with SHA-256 verification and overwrite
                protection.
              </p>
            )}

            {loadingFiles ? <LoadingCircle progress={-1} /> : null}

            {exportError ? (
              <p className="android-error-text">{exportError}</p>
            ) : null}

            {activeExport ? (
              <div className="android-export-status">
                <div className="android-panel-header">
                  <strong>
                    {activeExport.displayName} — {activeExport.phase}
                  </strong>
                  <span>{Math.round(activeExport.progress * 100)}%</span>
                </div>
                <div className="android-progress-track">
                  <div
                    className="android-progress-fill"
                    style={{
                      width: `${Math.max(
                        0,
                        Math.min(100, Math.round(activeExport.progress * 100))
                      )}%`,
                    }}
                  />
                </div>
                {activeExport.phase === "exporting" ||
                activeExport.phase === "verifying" ? (
                  <div className="android-panel-row">
                    <span className="android-muted">
                      {fileSize(activeExport.bytesTransferred)} /{" "}
                      {fileSize(activeExport.totalBytes)}
                    </span>
                    <Button
                      icon="cross"
                      onClick={() =>
                        void downloads.cancel(activeExport.downloadId)
                      }
                    >
                      Cancel export
                    </Button>
                  </div>
                ) : null}
                {activeExport.sha256 ? (
                  <div className="android-muted android-sha">
                    SHA-256 verified: {activeExport.sha256}
                  </div>
                ) : null}
              </div>
            ) : null}

            {installedFiles.length > 0 ? (
              <div className="android-upload-list">
                {installedFiles.map((file) => (
                  <div key={file.relativePath} className="android-file-row">
                    <div className="android-upload-info">
                      <div className="android-upload-name-wrap">
                        {file.relativePath}
                      </div>
                      <div className="android-muted">
                        {fileSize(file.sizeBytes)}
                      </div>
                    </div>
                    <Button
                      icon="download"
                      disabled={!safFolder}
                      onClick={() => void handleExportFile(file)}
                    >
                      Export
                    </Button>
                  </div>
                ))}
              </div>
            ) : !loadingFiles ? (
              <p className="android-muted">
                No files listed inside the app-private install folder yet.
              </p>
            ) : null}
          </section>
        ) : null}
      </div>
    </Page>
  );
};

const GamePage = (_props: MeatProps) => {
  const tab = useTab();
  const gameId = useAppSelector((rs) => {
    const id = ambientTab(rs, { tab }).location?.firstPathNumber;
    return Number.isNaN(id) ? undefined : id;
  });

  if (gameId === undefined) {
    return <ErrorState error={new Error("Missing game id in URL")} />;
  }
  return <AndroidGameView gameId={gameId} />;
};

export default GamePage;
