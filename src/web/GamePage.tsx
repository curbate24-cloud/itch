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
import PlaylistAddIcon from "renderer/basics/icons/PlaylistAddIcon";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { dispatchTabPageUpdate } from "renderer/helpers/tab-utils";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import AndroidInstallDialog from "web/AndroidInstallDialog";
import {
  butlerd,
  downloads,
  htmlGame,
  type AndroidDownloadSnapshot,
  type AndroidInstalledFile,
  type AndroidStorageInfo,
} from "web/bridge";
import {
  classifyUploadForAndroid,
  formatUploadPlatformTags,
  isHtmlUpload,
  resolveHtmlEntryPoint,
} from "web/html-game";
import {
  applyDownloadSnapshotToAutoExportJob,
  cancelAutoSafExport,
  clearAutoExportJob,
  enqueueAutoSafExport,
  getAutoExportJobForGame,
  getRelativeInstallSubdir,
  retryAutoSafExport,
  runAutoSafExportForGame,
  subscribeAutoExportJobs,
  type AutoSafExportJob,
} from "web/auto-saf-export";
import { isAndroidNative } from "web/native-bridge";
import { sanitizeUserErrorMessage } from "web/reactors/downloads";
import {
  addSafLocation,
  listSafLocations,
  type SafLocationEntry,
} from "web/saf-locations";
import { getAuthEpoch, isEpochCurrent } from "web/session-lifecycle";

export { formatUploadPlatformTags, getRelativeInstallSubdir };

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
  const [installedCaveDetail, setInstalledCaveDetail] = useState<Cave | null>(
    null
  );
  const [installSubdir, setInstallSubdir] = useState<string | null>(null);

  const [installDialogOpen, setInstallDialogOpen] = useState(false);
  const [confirmUninstallOpen, setConfirmUninstallOpen] = useState(false);
  const [secondaryFilesOpen, setSecondaryFilesOpen] = useState(false);
  const [queueBusy, setQueueBusy] = useState(false);
  const [launchError, setLaunchError] = useState<string | null>(null);
  const [launching, setLaunching] = useState(false);

  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [safLocations, setSafLocations] = useState<SafLocationEntry[]>([]);
  const [selectedSafUri, setSelectedSafUri] = useState<string | null>(null);
  const [installedFiles, setInstalledFiles] = useState<AndroidInstalledFile[]>(
    []
  );
  const [loadingFiles, setLoadingFiles] = useState(false);
  const [exportError, setExportError] = useState<string | null>(null);
  const [activeExport, setActiveExport] =
    useState<AndroidDownloadSnapshot | null>(null);
  const [autoExportJob, setAutoExportJob] = useState<AutoSafExportJob | null>(
    () => getAutoExportJobForGame(gameId)
  );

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

  const activeSafFolder = useMemo(() => {
    if (selectedSafUri) {
      return safLocations.find((loc) => loc.uri === selectedSafUri) ?? null;
    }
    return safLocations.find((loc) => loc.isDefault) ?? safLocations[0] ?? null;
  }, [safLocations, selectedSafUri]);

  const refreshSafLocations = useCallback(async () => {
    try {
      const list = await listSafLocations();
      setSafLocations(list);
      return list;
    } catch {
      return [] as SafLocationEntry[];
    }
  }, []);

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
        const detail = caveRes?.cave ?? null;
        setInstalledCaveDetail(detail);
        const subdir = getRelativeInstallSubdir(
          detail?.installInfo?.installFolder,
          storage.installsPath
        );
        setInstallSubdir(subdir);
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
        setExportError(
          sanitizeUserErrorMessage(err, "Failed reading installed files.")
        );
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
      setLaunchError(null);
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
        const [gameRes, storageRes, safList] = await Promise.all([
          butlerd.rcall(store, console as any, "Fetch.Game", { gameId }),
          downloads.storageInfo().catch(() => null),
          listSafLocations().catch(() => [] as SafLocationEntry[]),
        ]);
        if (cancelled || !isEpochCurrent(epoch)) return;
        if (storageRes) {
          setStorageInfo(storageRes);
        }
        setSafLocations(safList);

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
      } catch (err: any) {
        if (!cancelled && isEpochCurrent(epoch)) {
          setError(
            new Error(
              sanitizeUserErrorMessage(err, "Could not load game details.")
            )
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
      setInstalledCaveDetail(null);
      setInstallSubdir(null);
      setInstalledFiles([]);
      return;
    }
    void refreshInstalledFiles(installedCave, storageInfo);
  }, [installedCave?.id]);

  useEffect(() => {
    setAutoExportJob(getAutoExportJobForGame(gameId));
    return subscribeAutoExportJobs((jobs) => {
      setAutoExportJob(jobs.find((j) => j.gameId === gameId) ?? null);
    });
  }, [gameId]);

  useEffect(() => {
    if (!isAndroidNative()) {
      return;
    }
    let handle: { remove: () => Promise<void> } | null = null;
    let active = true;
    downloads
      .addProgressListener((snapshot) => {
        if (!active) return;
        applyDownloadSnapshotToAutoExportJob(snapshot);
        if (
          snapshot.downloadId.startsWith(`game-${gameId}-export-`) ||
          snapshot.downloadId.startsWith(`game-${gameId}-direxport-`)
        ) {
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

  // Only show Play when the installed upload is genuinely HTML5 AND an entry HTML file exists.
  const installedUploadIsHtml = isHtmlUpload(installedCaveDetail?.upload);
  const htmlEntryPoint = useMemo(
    () => (installedUploadIsHtml ? resolveHtmlEntryPoint(installedFiles) : null),
    [installedUploadIsHtml, installedFiles]
  );
  const canPlayHtml = Boolean(
    installedCave && installedUploadIsHtml && installSubdir && htmlEntryPoint
  );

  const isDuplicateQueued = Boolean(activeDownload) || queueBusy;

  const handleConfirmInstall = useCallback(
    (choice: {
      upload: Upload;
      exportSafUri: string | null;
      exportSafLabel: string | null;
    }) => {
      if (!game || isDuplicateQueued) return;
      setInstallDialogOpen(false);
      setQueueBusy(true);
      if (choice.exportSafUri) {
        setSelectedSafUri(choice.exportSafUri);
        try {
          enqueueAutoSafExport({
            gameId: game.id,
            gameTitle: game.title,
            treeUri: choice.exportSafUri,
            destinationLabel: choice.exportSafLabel ?? undefined,
          });
          dispatch(
            actions.statusMessage({
              message: `Downloading and verifying internally. Full game folder will export automatically to ${
                choice.exportSafLabel || "your selected folder"
              }.`,
            })
          );
        } catch (err: any) {
          setExportError(
            err?.message || "Could not schedule automatic folder export."
          );
        }
      } else {
        clearAutoExportJob(game.id);
      }
      dispatch(
        actions.queueGameInstall({
          game,
          uploadId: choice.upload.id,
        })
      );
      window.setTimeout(() => setQueueBusy(false), 800);
    },
    [dispatch, game, isDuplicateQueued]
  );

  const handleExportWholeFolder = useCallback(async () => {
    if (!game || !activeSafFolder?.uri || !installSubdir) return;
    setExportError(null);
    try {
      enqueueAutoSafExport({
        gameId: game.id,
        gameTitle: game.title,
        treeUri: activeSafFolder.uri,
        destinationLabel: activeSafFolder.displayName,
        caveId: installedCave?.id ?? null,
        sourceSubdir: installSubdir,
      });
      await runAutoSafExportForGame(game.id, {
        caveId: installedCave?.id,
        sourceSubdir: installSubdir,
        force: true,
      });
    } catch (err: any) {
      setExportError(
        sanitizeUserErrorMessage(err, "Could not start folder export.")
      );
    }
  }, [activeSafFolder, game, installSubdir, installedCave?.id]);

  const handleOpenInAppBrowser = useCallback(() => {
    if (!game?.url) return;
    dispatch(
      actions.navigate({
        wind: "root",
        url: game.url,
        resource: `games/${game.id}`,
      })
    );
  }, [dispatch, game?.id, game?.url]);

  const handlePlayHtmlGame = useCallback(async () => {
    if (!game || !installSubdir || !htmlEntryPoint || launching) return;
    setLaunchError(null);
    setLaunching(true);
    try {
      await htmlGame.launch({
        gameId: game.id,
        title: game.title,
        relativeSubdir: installSubdir,
        entryPath: htmlEntryPoint,
      });
    } catch (err: any) {
      setLaunchError(
        sanitizeUserErrorMessage(err, "Could not launch HTML5 game viewer.")
      );
    } finally {
      setLaunching(false);
    }
  }, [game, installSubdir, htmlEntryPoint, launching]);

  const handleUpdate = useCallback(() => {
    if (
      !availableUpdate ||
      availableUpdate.choices.length === 0 ||
      isDuplicateQueued
    ) {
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

  const handleConfirmUninstall = useCallback(() => {
    if (!installedCave) return;
    setConfirmUninstallOpen(false);
    dispatch(actions.queueCaveUninstall({ caveId: installedCave.id }));
  }, [dispatch, installedCave]);

  const handleAddSafFolder = useCallback(async (): Promise<SafLocationEntry | null> => {
    setExportError(null);
    const result = await addSafLocation();
    if (result.status === "cancelled") {
      return null;
    }
    if (result.status === "error") {
      setExportError(result.message);
      return null;
    }
    setSelectedSafUri(result.directory.uri);
    await refreshSafLocations();
    dispatch(actions.installLocationsChanged({}));
    if (installedCave) {
      await refreshInstalledFiles(installedCave, storageInfo);
    }
    return result.directory;
  }, [
    dispatch,
    installedCave,
    refreshInstalledFiles,
    refreshSafLocations,
    storageInfo,
  ]);

  const handleExportFile = useCallback(
    async (file: AndroidInstalledFile) => {
      if (!activeSafFolder?.uri) return;
      setExportError(null);
      const downloadId = `game-${gameId}-export-${Date.now()}`;
      try {
        const snapshot = await downloads.exportToSaf({
          downloadId,
          stagedRelativePath: file.relativePath,
          treeUri: activeSafFolder.uri,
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
        setExportError(
          sanitizeUserErrorMessage(err, "Export failed.")
        );
      }
    },
    [activeSafFolder, gameId]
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
  const installedUpload = installedCaveDetail?.upload;
  const installedVersion =
    installedCaveDetail?.build?.userVersion ||
    (installedCaveDetail?.build?.version
      ? `Build ${installedCaveDetail.build.version}`
      : undefined);

  return (
    <Page>
      <div className="android-game-page">
        <div className="android-view-eyebrow">
          <Icon icon={installedCave ? "checkmark" : "heart-filled"} />{" "}
          {installedCave ? "Installed Game" : "Game Details"}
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
              {installedVersion ? (
                <span className="android-platform-tag">
                  {installedVersion}
                </span>
              ) : null}
              {installedUpload ? (
                formatUploadPlatformTags(installedUpload).map((tag) => (
                  <span key={tag} className="android-platform-tag">
                    {tag}
                  </span>
                ))
              ) : null}
              {availableUpdate ? (
                <span className="android-status-badge update">
                  <Icon icon="upload-to-cloud" /> Update available
                </span>
              ) : null}
            </div>

            <div className="android-game-actions">
              {canPlayHtml ? (
                <Button
                  primary
                  icon="play"
                  disabled={launching}
                  onClick={() => void handlePlayHtmlGame()}
                >
                  {launching ? "Opening…" : "Play"}
                </Button>
              ) : null}

              <Button
                primary={!canPlayHtml}
                icon="download"
                disabled={isDuplicateQueued || allUploads.length === 0}
                onClick={() => dispatch(actions.queueGameInstall({ game }))}
              >
                {activeDownload
                  ? "Download in progress…"
                  : installedCave
                  ? "Reinstall / Switch upload"
                  : "Install"}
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
                iconComponent={<PlaylistAddIcon />}
                onClick={() =>
                  dispatch(
                    actions.openGameCollectionsDialog({ gameId: game.id })
                  )
                }
              >
                Add to Collection
              </Button>

              {installedCave ? (
                <Button
                  icon="cog"
                  onClick={() => dispatch(actions.manageGame({ game }))}
                >
                  Manage
                </Button>
              ) : null}

              {installedCave ? (
                <Button
                  icon="delete"
                  disabled={isDuplicateQueued}
                  onClick={() => setConfirmUninstallOpen(true)}
                >
                  Uninstall
                </Button>
              ) : null}

              {isAndroidNative() && game.url ? (
                <Button
                  icon="earth"
                  onClick={handleOpenInAppBrowser}
                >
                  View in app
                </Button>
              ) : null}

              <Button
                icon="open"
                onClick={() =>
                  dispatch(actions.openInExternalBrowser({ url: game.url }))
                }
              >
                Open externally
              </Button>
            </div>

            {launchError ? (
              <p className="android-error-text">{launchError}</p>
            ) : null}

            {installedCave && !installedUploadIsHtml && !loadingFiles ? (
              <p className="android-note">
                This installed upload is not an HTML5 browser game. Windows,
                Linux, and macOS binaries cannot run on Android; you can manage
                or uninstall it here, or install an HTML5 version if one is
                available.
              </p>
            ) : null}

            {installedCave &&
            installedUploadIsHtml &&
            !loadingFiles &&
            !htmlEntryPoint ? (
              <p className="android-note">
                An HTML5 upload is installed, but no <code>index.html</code>{" "}
                entry file was detected inside the package.
              </p>
            ) : null}
          </div>
        </div>

        {/* Inline uninstall confirmation */}
        {confirmUninstallOpen && installedCave ? (
          <section className="android-panel android-panel-error">
            <div className="android-panel-header">
              <strong>Uninstall {game.title}?</strong>
            </div>
            <p className="android-muted">
              This removes the installed files (
              {fileSize(installedCave.installedSize ?? 0)}) from app-private
              storage.
            </p>
            <div className="android-game-actions">
              <Button onClick={() => setConfirmUninstallOpen(false)}>
                Cancel
              </Button>
              <Button primary icon="delete" onClick={handleConfirmUninstall}>
                Uninstall
              </Button>
            </div>
          </section>
        ) : null}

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
                  View downloads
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

        {/* Automatic full-directory SAF export status */}
        {autoExportJob ? (
          <section
            className={`android-panel${
              autoExportJob.status === "failed"
                ? " android-panel-error"
                : autoExportJob.status === "completed"
                ? " android-panel-success"
                : autoExportJob.status === "exporting"
                ? " android-panel-active"
                : ""
            }`}
          >
            <div className="android-panel-header">
              <strong>
                <Icon icon="folder-open" />{" "}
                {autoExportJob.status === "pending"
                  ? "Auto-export queued"
                  : autoExportJob.status === "exporting"
                  ? "Exporting game folder…"
                  : autoExportJob.status === "completed"
                  ? "Folder exported"
                  : autoExportJob.status === "cancelled"
                  ? "Folder export cancelled"
                  : "Folder export failed"}
              </strong>
              <span className="android-muted">
                {autoExportJob.destinationLabel} / {autoExportJob.folderName}
              </span>
            </div>

            {autoExportJob.status === "pending" ? (
              <p className="android-muted">
                Once Butler finishes downloading and verifying, the entire game
                folder will be copied automatically to{" "}
                <strong>{autoExportJob.destinationLabel}</strong>.
              </p>
            ) : null}

            {autoExportJob.status === "exporting" ? (
              <>
                <div className="android-progress-track">
                  <div
                    className="android-progress-fill"
                    style={{
                      width: `${
                        autoExportJob.totalFiles > 0
                          ? Math.max(
                              2,
                              Math.min(
                                100,
                                Math.round(
                                  (autoExportJob.filesCompleted /
                                    autoExportJob.totalFiles) *
                                    100
                                )
                              )
                            )
                          : 5
                      }%`,
                    }}
                  />
                </div>
                <div className="android-panel-row">
                  <span className="android-muted">
                    {autoExportJob.filesCompleted} / {autoExportJob.totalFiles}{" "}
                    files
                    {autoExportJob.currentFile
                      ? ` · ${autoExportJob.currentFile}`
                      : ""}
                  </span>
                  <Button
                    icon="cross"
                    onClick={() => void cancelAutoSafExport(game.id)}
                  >
                    Cancel export
                  </Button>
                </div>
              </>
            ) : null}

            {autoExportJob.status === "completed" ? (
              <p className="android-success-text">
                Exported {autoExportJob.filesCompleted} /{" "}
                {autoExportJob.totalFiles} files to{" "}
                <strong>{autoExportJob.destinationLabel}</strong>/
                {autoExportJob.folderName}. Verified internal copy is kept for
                updates and management.
              </p>
            ) : null}

            {autoExportJob.status === "failed" ||
            autoExportJob.status === "cancelled" ? (
              <>
                <p
                  className={
                    autoExportJob.status === "failed"
                      ? "android-error-text"
                      : "android-muted"
                  }
                >
                  {autoExportJob.errorMessage ||
                    "Export did not complete. Your verified files remain safely saved inside the app."}
                </p>
                <div className="android-game-actions">
                  <Button
                    primary
                    icon="repeat"
                    onClick={() =>
                      void retryAutoSafExport(game.id, {
                        caveId: installedCave?.id,
                        sourceSubdir: installSubdir ?? undefined,
                      })
                    }
                  >
                    Retry export
                  </Button>
                  <Button
                    icon="cross"
                    onClick={() => clearAutoExportJob(game.id)}
                  >
                    Dismiss
                  </Button>
                </div>
              </>
            ) : null}
          </section>
        ) : null}

        {/* Last failed download status */}
        {!activeDownload && lastFinishedForGame?.error ? (
          <section className="android-panel android-panel-error">
            <div className="android-panel-header">
              <strong>Last download failed</strong>
            </div>
            <p className="android-error-text">
              {sanitizeUserErrorMessage(
                lastFinishedForGame.errorMessage || lastFinishedForGame.error,
                "The download failed. Please check your connection and retry."
              )}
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

        {/* Available Uploads overview */}
        <section className="android-panel">
          <div className="android-panel-header">
            <strong>Available uploads ({allUploads.length})</strong>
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
              Manage install locations
            </Button>
          </div>

          {allUploads.length === 0 ? (
            <p className="android-muted">
              No downloadable uploads were returned for this game.
            </p>
          ) : (
            <div className="android-upload-list">
              {allUploads.map((upload) => {
                const info = classifyUploadForAndroid(upload);
                return (
                  <div key={upload.id} className="android-file-row">
                    <div className="android-upload-info">
                      <div className="android-upload-name-wrap">
                        <Icon
                          icon={
                            info.category === "html" ? "html5" : "download"
                          }
                        />{" "}
                        {formatUploadTitle(upload)}
                      </div>
                      <div className="android-status-tags">
                        {info.platformTags.map((tag) => (
                          <span key={tag} className="android-platform-tag">
                            {tag}
                          </span>
                        ))}
                        <span className="android-muted">
                          {fileSize(upload.size || 0)}
                        </span>
                        {info.category === "html" ? (
                          <span className="android-status-badge installed">
                            Playable in-app
                          </span>
                        ) : null}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Secondary collapsible installed files & optional SAF export */}
        {installedCave ? (
          <section className="android-panel">
            <button
              type="button"
              className="android-collapsible-toggle"
              aria-expanded={secondaryFilesOpen}
              onClick={() => setSecondaryFilesOpen((prev) => !prev)}
            >
              <span>
                <Icon icon="folder" /> Installed files ({installedFiles.length})
                &amp; optional SAF export
              </span>
              <Icon
                icon={secondaryFilesOpen ? "triangle-down" : "triangle-right"}
              />
            </button>

            {secondaryFilesOpen ? (
              <div className="android-collapsible-body">
                <div className="android-panel-row">
                  <span className="android-muted">
                    {activeSafFolder ? (
                      <>
                        Export copy destination:{" "}
                        <strong>{activeSafFolder.displayName}</strong>
                      </>
                    ) : (
                      "No SAF export folder selected."
                    )}
                  </span>
                  <div className="android-game-actions">
                    <Button
                      primary
                      icon="folder-open"
                      disabled={
                        loadingFiles ||
                        !activeSafFolder ||
                        !installSubdir ||
                        autoExportJob?.status === "exporting"
                      }
                      onClick={() => void handleExportWholeFolder()}
                    >
                      Export full folder
                    </Button>
                    <Button
                      icon="folder-open"
                      disabled={loadingFiles}
                      onClick={() => void handleAddSafFolder()}
                    >
                      {activeSafFolder ? "Add / Change folder" : "Choose folder"}
                    </Button>
                  </div>
                </div>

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
                          disabled={!activeSafFolder}
                          onClick={() => void handleExportFile(file)}
                        >
                          Export copy
                        </Button>
                      </div>
                    ))}
                  </div>
                ) : !loadingFiles ? (
                  <p className="android-muted">
                    No files listed inside the app-private install folder yet.
                  </p>
                ) : null}
              </div>
            ) : null}
          </section>
        ) : null}
      </div>

      {installDialogOpen ? (
        <AndroidInstallDialog
          game={game}
          uploads={uploads}
          incompatibleUploads={incompatibleUploads}
          storageInfo={storageInfo}
          safLocations={safLocations}
          busy={isDuplicateQueued}
          onAddSafLocation={handleAddSafFolder}
          onCancel={() => setInstallDialogOpen(false)}
          onConfirmInstall={handleConfirmInstall}
        />
      ) : null}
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
