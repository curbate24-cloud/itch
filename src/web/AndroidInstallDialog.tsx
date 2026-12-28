import type {
  DiskUsageInfo,
  Game,
  InstallPlanUploadResult,
  Upload,
} from "common/butlerd/messages";
import { fileSize } from "common/format/filesize";
import { formatUploadTitle } from "common/format/upload";
import React, { useEffect, useMemo, useState } from "react";
import Button from "renderer/basics/Button";
import Cover from "renderer/basics/Cover";
import Icon from "renderer/basics/Icon";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { butlerd, type AndroidStorageInfo } from "web/bridge";
import {
  classifyUploadForAndroid,
  groupUploadsForInstallDialog,
  isHtmlUpload,
} from "web/html-game";
import { getAuthEpoch, isEpochCurrent } from "web/session-lifecycle";
import type { SafLocationEntry } from "web/saf-locations";
import {
  APP_PRIVATE_DESTINATION_ID,
  getPreferredInstallDestination,
  setPreferredInstallDestination,
} from "web/auto-saf-export";

export const APP_PRIVATE_LOCATION_KEY = APP_PRIVATE_DESTINATION_ID;

export interface AndroidInstallDialogProps {
  game: Game;
  uploads: Upload[];
  incompatibleUploads: Upload[];
  initialUploadId?: number;
  storageInfo: AndroidStorageInfo | null;
  safLocations: SafLocationEntry[];
  busy?: boolean;
  onAddSafLocation: () => Promise<SafLocationEntry | null>;
  onCancel: () => void;
  onConfirmInstall: (choice: {
    upload: Upload;
    exportSafUri: string | null;
    exportSafLabel: string | null;
  }) => void;
}

/**
 * Faithful Android adaptation of the official desktop `PlanInstall` dialog:
 * - Game cover, title, short text, and platform icons
 * - Grouped "Install" upload dropdown (HTML5 playable first, then OTHER DOWNLOADS)
 * - "To location" dropdown (App-private Butler POSIX storage + optional SAF export folders + Add location)
 * - Disk space required (from `Install.PlanUpload` when available, else archive size labeled clearly)
 * - Disk space available (real Android StatFs free space with checkmark/warning)
 */
const AndroidInstallDialog: React.FC<AndroidInstallDialogProps> = ({
  game,
  uploads,
  incompatibleUploads,
  initialUploadId,
  storageInfo,
  safLocations,
  busy = false,
  onAddSafLocation,
  onCancel,
  onConfirmInstall,
}) => {
  const grouped = useMemo(
    () => groupUploadsForInstallDialog(uploads, incompatibleUploads),
    [uploads, incompatibleUploads]
  );
  const allUploads = useMemo(
    () => [...grouped.primary, ...grouped.other],
    [grouped]
  );

  const [selectedUploadId, setSelectedUploadId] = useState<number | undefined>(
    () => {
      if (
        initialUploadId !== undefined &&
        allUploads.some((u) => u.id === initialUploadId)
      ) {
        return initialUploadId;
      }
      return grouped.primary[0]?.id ?? grouped.other[0]?.id;
    }
  );
  const [selectedLocationKey, setSelectedLocationKey] = useState<string>(() => {
    const preferred = getPreferredInstallDestination();
    if (
      preferred !== APP_PRIVATE_LOCATION_KEY &&
      safLocations.some((loc) => loc.uri === preferred && loc.valid)
    ) {
      return preferred;
    }
    return APP_PRIVATE_LOCATION_KEY;
  });
  const [uploadMenuOpen, setUploadMenuOpen] = useState(false);
  const [locationMenuOpen, setLocationMenuOpen] = useState(false);
  const [addingLocation, setAddingLocation] = useState(false);

  const [planning, setPlanning] = useState(false);
  const [planDiskUsage, setPlanDiskUsage] = useState<DiskUsageInfo | null>(
    null
  );
  const [planError, setPlanError] = useState<string | null>(null);

  const selectedUpload = useMemo(
    () => allUploads.find((u) => u.id === selectedUploadId),
    [allUploads, selectedUploadId]
  );
  const selectedClassification = useMemo(
    () =>
      selectedUpload ? classifyUploadForAndroid(selectedUpload) : undefined,
    [selectedUpload]
  );
  const selectedSafFolder = useMemo(
    () =>
      selectedLocationKey === APP_PRIVATE_LOCATION_KEY
        ? null
        : safLocations.find((loc) => loc.uri === selectedLocationKey) ?? null,
    [safLocations, selectedLocationKey]
  );

  // Query Butler's real Install.PlanUpload for exact extracted disk requirement.
  useEffect(() => {
    if (!selectedUpload?.id) {
      setPlanDiskUsage(null);
      setPlanError(null);
      return;
    }
    let cancelled = false;
    const epoch = getAuthEpoch();
    setPlanning(true);
    setPlanDiskUsage(null);
    setPlanError(null);

    const fakeStore = { getState: () => ({} as any), dispatch: () => {} } as any;
    butlerd
      .rcall(fakeStore, console as any, "Install.PlanUpload", {
        uploadId: selectedUpload.id,
      })
      .then((res: InstallPlanUploadResult) => {
        if (cancelled || !isEpochCurrent(epoch)) return;
        const usage = res?.info?.diskUsage ?? null;
        if (res?.info?.errorMessage) {
          setPlanError(res.info.errorMessage);
        } else {
          setPlanDiskUsage(usage);
        }
      })
      .catch(() => {
        if (!cancelled && isEpochCurrent(epoch)) {
          // Non-fatal: fall back to showing upload archive size clearly labeled.
          setPlanDiskUsage(null);
        }
      })
      .finally(() => {
        if (!cancelled && isEpochCurrent(epoch)) {
          setPlanning(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [selectedUpload?.id]);

  // Escape key dismisses open dropdown first, then closes dialog.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      if (uploadMenuOpen) {
        setUploadMenuOpen(false);
        return;
      }
      if (locationMenuOpen) {
        setLocationMenuOpen(false);
        return;
      }
      onCancel();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [uploadMenuOpen, locationMenuOpen, onCancel]);

  const freeBytes = storageInfo?.availableBytes ?? 0;
  const hasRealDiskUsage = Boolean(
    planDiskUsage &&
      (planDiskUsage.neededFreeSpace > 0 || planDiskUsage.finalDiskUsage > 0)
  );
  const requiredBytes = hasRealDiskUsage
    ? Math.max(
        planDiskUsage!.neededFreeSpace || 0,
        planDiskUsage!.finalDiskUsage || 0
      )
    : selectedUpload?.size ?? 0;
  const requiredLabel = hasRealDiskUsage
    ? "Disk space required"
    : "Download size";
  const enoughSpace =
    storageInfo === null || requiredBytes <= 0 || freeBytes >= requiredBytes;
  const canConfirm = Boolean(selectedUpload) && !busy && !addingLocation;

  const handleAddLocation = async () => {
    setLocationMenuOpen(false);
    setAddingLocation(true);
    try {
      const added = await onAddSafLocation();
      if (added) {
        setSelectedLocationKey(added.uri);
      }
    } finally {
      setAddingLocation(false);
    }
  };

  return (
    <div
      className="android-install-overlay"
      role="dialog"
      aria-modal="true"
      aria-label={`Install ${game.title}`}
    >
      <button
        type="button"
        className="android-install-backdrop"
        aria-label="Cancel install dialog"
        onClick={() => {
          setUploadMenuOpen(false);
          setLocationMenuOpen(false);
          onCancel();
        }}
      />

      <div className="android-install-modal">
        <div className="android-install-modal-header">
          <span className="android-install-modal-title">{game.title}</span>
          <button
            type="button"
            className="android-install-close-btn"
            aria-label="Close"
            onClick={onCancel}
          >
            <Icon icon="cross" />
          </button>
        </div>

        <div className="android-install-modal-body">
          {/* Game hero card matching official PlanInstall modal */}
          <div className="android-install-hero">
            <div className="android-install-cover">
              <Cover
                hover={false}
                coverUrl={game.coverUrl}
                stillCoverUrl={game.stillCoverUrl}
                alt={game.title}
              />
            </div>
            <div className="android-install-hero-meta">
              <div className="android-install-game-name">{game.title}</div>
              {game.shortText ? (
                <div className="android-install-short-text">
                  {game.shortText}
                </div>
              ) : null}
              <div className="android-status-tags">
                <span className="android-muted">
                  {game.classification === "game"
                    ? "A game"
                    : game.classification || "Item"}
                </span>
                {game.embed ? (
                  <span className="android-platform-tag">HTML5</span>
                ) : null}
                {game.platforms?.windows ? (
                  <span className="android-platform-tag">Windows</span>
                ) : null}
                {game.platforms?.osx ? (
                  <span className="android-platform-tag">macOS</span>
                ) : null}
                {game.platforms?.linux ? (
                  <span className="android-platform-tag">Linux</span>
                ) : null}
              </div>
            </div>
          </div>

          {/* Install upload dropdown row */}
          <div className="android-install-row">
            <label className="android-install-label">Install</label>
            <div className="android-install-control">
              <button
                type="button"
                className="android-install-dropdown-btn"
                aria-expanded={uploadMenuOpen}
                onClick={() => {
                  setLocationMenuOpen(false);
                  setUploadMenuOpen((prev) => !prev);
                }}
              >
                <span className="android-install-dropdown-text">
                  {selectedUpload ? (
                    <>
                      <Icon
                        icon={
                          isHtmlUpload(selectedUpload) ? "html5" : "download"
                        }
                      />
                      <span className="android-install-option-name">
                        {formatUploadTitle(selectedUpload)}
                      </span>
                      <span className="android-muted">
                        {fileSize(selectedUpload.size || 0)}
                      </span>
                    </>
                  ) : (
                    <span className="android-muted">No uploads available</span>
                  )}
                </span>
                <Icon icon="triangle-down" />
              </button>

              {uploadMenuOpen ? (
                <div className="android-install-dropdown-menu" role="listbox">
                  {grouped.primary.map((upload) => {
                    const active = upload.id === selectedUploadId;
                    return (
                      <button
                        key={upload.id}
                        type="button"
                        role="option"
                        aria-selected={active}
                        className={`android-install-option${
                          active ? " active" : ""
                        }`}
                        onClick={() => {
                          setSelectedUploadId(upload.id);
                          setUploadMenuOpen(false);
                        }}
                      >
                        <Icon icon={active ? "checkmark" : "html5"} />
                        <span className="android-install-option-name">
                          {formatUploadTitle(upload)}
                        </span>
                        <span className="android-platform-tag">HTML5</span>
                        <span className="android-muted">
                          {fileSize(upload.size || 0)}
                        </span>
                      </button>
                    );
                  })}

                  {grouped.other.length > 0 ? (
                    <>
                      <div className="android-install-section-label">
                        Other downloads
                      </div>
                      {grouped.other.map((upload) => {
                        const active = upload.id === selectedUploadId;
                        const info = classifyUploadForAndroid(upload);
                        return (
                          <button
                            key={upload.id}
                            type="button"
                            role="option"
                            aria-selected={active}
                            className={`android-install-option other${
                              active ? " active" : ""
                            }`}
                            onClick={() => {
                              setSelectedUploadId(upload.id);
                              setUploadMenuOpen(false);
                            }}
                          >
                            <Icon icon={active ? "checkmark" : "warning"} />
                            <span className="android-install-option-name">
                              {formatUploadTitle(upload)}
                            </span>
                            <span className="android-muted">
                              {info.platformTags.join(", ")} ·{" "}
                              {fileSize(upload.size || 0)}
                            </span>
                          </button>
                        );
                      })}
                    </>
                  ) : null}
                </div>
              ) : null}
            </div>
          </div>

          {selectedClassification?.warningLabel ? (
            <p className="android-install-warning">
              <Icon icon="warning" /> {selectedClassification.warningLabel}
            </p>
          ) : null}

          {/* To location dropdown row */}
          <div className="android-install-row">
            <label className="android-install-label">To location</label>
            <div className="android-install-control">
              <button
                type="button"
                className="android-install-dropdown-btn"
                aria-expanded={locationMenuOpen}
                onClick={() => {
                  setUploadMenuOpen(false);
                  setLocationMenuOpen((prev) => !prev);
                }}
              >
                <span className="android-install-dropdown-text">
                  <Icon icon="folder" />
                  <span className="android-install-option-name">
                    {selectedSafFolder
                      ? `${selectedSafFolder.displayName} (export copy)`
                      : "App-private Butler storage"}
                  </span>
                  {storageInfo ? (
                    <span className="android-muted">{fileSize(freeBytes)}</span>
                  ) : null}
                </span>
                <Icon icon="triangle-down" />
              </button>

              {locationMenuOpen ? (
                <div className="android-install-dropdown-menu" role="listbox">
                  <button
                    type="button"
                    role="option"
                    aria-selected={
                      selectedLocationKey === APP_PRIVATE_LOCATION_KEY
                    }
                    className={`android-install-option${
                      selectedLocationKey === APP_PRIVATE_LOCATION_KEY
                        ? " active"
                        : ""
                    }`}
                    onClick={() => {
                      setSelectedLocationKey(APP_PRIVATE_LOCATION_KEY);
                      setLocationMenuOpen(false);
                    }}
                  >
                    <Icon
                      icon={
                        selectedLocationKey === APP_PRIVATE_LOCATION_KEY
                          ? "checkmark"
                          : "folder"
                      }
                    />
                    <span className="android-install-option-name">
                      App-private Butler storage
                    </span>
                    {storageInfo ? (
                      <span className="android-muted">
                        {fileSize(freeBytes)} free
                      </span>
                    ) : null}
                  </button>

                  {safLocations.map((loc) => {
                    const active = selectedLocationKey === loc.uri;
                    return (
                      <button
                        key={loc.uri}
                        type="button"
                        role="option"
                        aria-selected={active}
                        className={`android-install-option${
                          active ? " active" : ""
                        }`}
                        onClick={() => {
                          setSelectedLocationKey(loc.uri);
                          setLocationMenuOpen(false);
                        }}
                      >
                        <Icon icon={active ? "checkmark" : "folder-open"} />
                        <span className="android-install-option-name">
                          {loc.displayName}
                        </span>
                        <span className="android-muted">
                          SAF export copy
                        </span>
                      </button>
                    );
                  })}

                  <button
                    type="button"
                    className="android-install-option add-location"
                    disabled={addingLocation}
                    onClick={() => void handleAddLocation()}
                  >
                    <Icon icon="plus" />
                    <span className="android-install-option-name">
                      {addingLocation ? "Opening picker…" : "Add location"}
                    </span>
                  </button>
                </div>
              ) : null}
            </div>
          </div>

          {selectedSafFolder ? (
            <p className="android-note">
              Downloads and verifies in app-private storage, then automatically
              exports the complete game folder to{" "}
              <strong>{selectedSafFolder.displayName}</strong>. Verified files
              stay saved internally if an export is interrupted or cancelled.
            </p>
          ) : (
            <p className="android-note">
              Installs and verifies inside app-private storage for fast offline
              management and updates.
            </p>
          )}

          {/* Disk space rows matching official PlanInstall modal */}
          <div className="android-install-space-box">
            <div className="android-install-space-row">
              <span className="android-install-space-label">
                {requiredLabel}
              </span>
              <span className="android-install-space-val">
                {planning ? (
                  <LoadingCircle progress={-1} />
                ) : requiredBytes > 0 ? (
                  fileSize(requiredBytes)
                ) : (
                  "Unknown"
                )}
              </span>
            </div>
            <div className="android-install-space-row">
              <span className="android-install-space-label">
                Disk space available
              </span>
              <span
                className={`android-install-space-val${
                  enoughSpace ? " ok" : " low"
                }`}
              >
                {storageInfo ? (
                  <>
                    {fileSize(freeBytes)}{" "}
                    <Icon icon={enoughSpace ? "checkmark" : "warning"} />
                  </>
                ) : (
                  "Unavailable"
                )}
              </span>
            </div>
            {planError ? <p className="android-note">{planError}</p> : null}
            {!enoughSpace ? (
              <p className="android-error-text">
                Available storage appears lower than the estimated install size.
              </p>
            ) : null}
          </div>
        </div>

        <div className="android-install-modal-footer">
          <Button onClick={onCancel}>Cancel</Button>
          <Button
            primary
            icon="download"
            disabled={!canConfirm}
            onClick={() => {
              if (!selectedUpload) return;
              try {
                setPreferredInstallDestination(
                  selectedSafFolder?.uri ?? APP_PRIVATE_LOCATION_KEY
                );
              } catch {
                // Non-fatal: still proceed with the chosen destination for this install.
              }
              onConfirmInstall({
                upload: selectedUpload,
                exportSafUri: selectedSafFolder?.uri ?? null,
                exportSafLabel: selectedSafFolder?.displayName ?? null,
              });
            }}
          >
            {busy ? "Queuing…" : "Install"}
          </Button>
        </div>
      </div>
    </div>
  );
};

export default AndroidInstallDialog;
