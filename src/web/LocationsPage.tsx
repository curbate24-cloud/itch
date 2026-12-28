import { actions } from "common/actions";
import type { InstallLocationSummary } from "common/butlerd/messages";
import { fileSize } from "common/format/filesize";
import React, { useCallback, useEffect, useMemo, useState } from "react";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { dispatchTabPageUpdate } from "renderer/helpers/tab-utils";
import { useAppDispatch } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import {
  butlerd,
  downloads,
  type AndroidStorageInfo,
} from "web/bridge";
import { isAndroidNative } from "web/native-bridge";
import {
  APP_PRIVATE_DESTINATION_ID,
  getPreferredInstallDestination,
  setPreferredInstallDestination,
} from "web/auto-saf-export";
import {
  addSafLocation,
  listSafLocations,
  removeSafLocation,
  setDefaultSafLocation,
  type SafLocationEntry,
} from "web/saf-locations";

const LocationsPage = (_props: MeatProps) => {
  const tab = useTab();
  const dispatch = useAppDispatch();
  const nativeAndroid = isAndroidNative();
  const store = useMemo(
    () => ({ getState: () => ({} as any), dispatch } as any),
    [dispatch]
  );

  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [butlerLocations, setButlerLocations] = useState<
    InstallLocationSummary[]
  >([]);
  const [safLocations, setSafLocations] = useState<SafLocationEntry[]>([]);
  const [preferredDest, setPreferredDest] = useState<string>(() =>
    getPreferredInstallDestination()
  );
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  useEffect(() => {
    dispatchTabPageUpdate(
      { tab, dispatch },
      { label: "Install Locations" }
    );
  }, [tab, dispatch]);

  const refreshAll = useCallback(async () => {
    if (!nativeAndroid) {
      setLoading(false);
      return;
    }
    setLoading(true);
    setError(null);
    try {
      const [storageRes, safRes, butlerRes] = await Promise.all([
        downloads.storageInfo().catch(() => null),
        listSafLocations().catch(() => [] as SafLocationEntry[]),
        butlerd
          .rcall(store, console as any, "Install.Locations.List", {})
          .catch(() => null),
      ]);
      if (storageRes) {
        setStorageInfo(storageRes);
      }
      setSafLocations(safRes);
      setPreferredDest(getPreferredInstallDestination());
      const locs = butlerRes?.installLocations;
      setButlerLocations(Array.isArray(locs) ? locs : []);
    } catch (err: any) {
      setError(err?.message || "Could not load storage locations.");
    } finally {
      setLoading(false);
    }
  }, [nativeAndroid, store]);

  useEffect(() => {
    void refreshAll();
  }, [refreshAll]);

  const handleAddSaf = useCallback(async () => {
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      const result = await addSafLocation();
      if (result.status === "cancelled") {
        // User backed out of system folder picker — not an error.
        return;
      }
      if (result.status === "error") {
        setError(result.message);
        return;
      }
      setNotice(`Added export folder "${result.directory.displayName}".`);
      dispatch(actions.installLocationsChanged({}));
      await refreshAll();
    } finally {
      setBusy(false);
    }
  }, [dispatch, refreshAll]);

  const handleUseAppPrivateDefault = useCallback(() => {
    setError(null);
    try {
      const saved = setPreferredInstallDestination(APP_PRIVATE_DESTINATION_ID);
      setPreferredDest(saved);
      setNotice(
        "New installs will stay in app-private Butler storage unless you pick a folder in the install dialog."
      );
    } catch (err: any) {
      setError(err?.message || "Could not update default install destination.");
    }
  }, []);

  const handleSetDefault = useCallback(
    async (uri: string, displayName: string) => {
      setBusy(true);
      setError(null);
      setNotice(null);
      try {
        const res = await setDefaultSafLocation(uri);
        if (!res.ok) {
          setError(res.message || "Could not set default export folder.");
          return;
        }
        const saved = setPreferredInstallDestination(uri);
        setPreferredDest(saved);
        setNotice(
          `New installs will automatically export their full game folder to "${displayName}".`
        );
        await refreshAll();
      } finally {
        setBusy(false);
      }
    },
    [refreshAll]
  );

  const handleRemoveSaf = useCallback(
    async (uri: string, displayName: string) => {
      setBusy(true);
      setError(null);
      setNotice(null);
      try {
        const res = await removeSafLocation(uri);
        if (!res.ok) {
          setError(res.message || "Could not release folder permission.");
          return;
        }
        if (preferredDest === uri) {
          setPreferredInstallDestination(APP_PRIVATE_DESTINATION_ID);
          setPreferredDest(APP_PRIVATE_DESTINATION_ID);
        }
        setNotice(`Removed "${displayName}" and released its permission.`);
        dispatch(actions.installLocationsChanged({}));
        await refreshAll();
      } finally {
        setBusy(false);
      }
    },
    [dispatch, preferredDest, refreshAll]
  );

  const totalInstalledBytes = butlerLocations.reduce(
    (sum, loc) => sum + (loc.sizeInfo?.installedSize ?? 0),
    0
  );
  const freeBytes = storageInfo?.availableBytes ?? 0;
  const totalBytes = storageInfo?.totalBytes ?? 0;
  const usedPct =
    totalBytes > 0
      ? Math.max(
          0,
          Math.min(100, Math.round(((totalBytes - freeBytes) / totalBytes) * 100))
        )
      : 0;

  return (
    <Page>
      <div className="android-game-page">
        <div className="android-panel-header">
          <div>
            <h1 className="android-game-title">Install Locations</h1>
            <p className="android-muted">
              Manage app-private Butler install storage and user-selected Android
              export folders (SAF).
            </p>
          </div>
          <Button
            icon="repeat"
            disabled={loading || busy || !nativeAndroid}
            onClick={() => void refreshAll()}
          >
            Refresh
          </Button>
        </div>

        {error ? (
          <section className="android-panel android-panel-error">
            <p className="android-error-text">{error}</p>
          </section>
        ) : null}

        {notice ? (
          <section className="android-panel android-panel-success">
            <p className="android-success-text">{notice}</p>
          </section>
        ) : null}

        {!nativeAndroid ? (
          <section className="android-panel">
            <p className="android-muted">
              Android Storage Access Framework folder selection and app-private
              Butler storage probes are only available inside the Android app.
            </p>
          </section>
        ) : null}

        {loading && nativeAndroid ? (
          <section className="android-panel android-game-loading">
            <LoadingCircle progress={-1} />
          </section>
        ) : null}

        {/* Section 1: Actual Butler POSIX Install Storage */}
        {nativeAndroid && !loading ? (
          <section className="android-panel">
            <div className="android-panel-header">
              <strong>
                <Icon icon="folder" /> App-Private Butler Storage (Internal POSIX)
              </strong>
              {preferredDest === APP_PRIVATE_DESTINATION_ID ? (
                <span className="android-status-badge installed">Default</span>
              ) : (
                <Button
                  icon="checkmark"
                  disabled={busy}
                  onClick={handleUseAppPrivateDefault}
                >
                  Use as default
                </Button>
              )}
            </div>

            {storageInfo ? (
              <>
                <div className="android-storage-summary">
                  <div className="android-muted">
                    Free: <strong>{fileSize(freeBytes)}</strong> of{" "}
                    {fileSize(totalBytes)} ({usedPct}% device storage used)
                  </div>
                  <div className="android-muted">
                    Installed games:{" "}
                    <strong>{fileSize(totalInstalledBytes)}</strong>
                  </div>
                </div>
                <div className="android-progress-track">
                  <div
                    className="android-progress-fill"
                    style={{ width: `${usedPct}%` }}
                  />
                </div>
                <div className="android-path-box">{storageInfo.installsPath}</div>
              </>
            ) : (
              <p className="android-muted">
                Could not query device free space right now.
              </p>
            )}

            <div className="android-game-actions">
              <Button
                icon="list"
                onClick={() =>
                  dispatch(
                    actions.navigate({
                      wind: "root",
                      url: "itch://library/installed",
                    })
                  )
                }
              >
                View installed games
              </Button>
            </div>

            <p className="android-note">
              Butler downloads, extracts, and verifies games inside this
              app-private POSIX directory because Android content:// URIs cannot
              be used directly by native Butler.
            </p>
          </section>
        ) : null}

        {/* Section 2: Saved Android SAF Export Folders */}
        {nativeAndroid && !loading ? (
          <section className="android-panel">
            <div className="android-panel-header">
              <strong>
                <Icon icon="folder-open" /> Saved Export Folders (Android SAF)
              </strong>
              <Button
                primary
                icon="plus"
                disabled={busy}
                onClick={() => void handleAddSaf()}
              >
                Add location
              </Button>
            </div>

            <p className="android-note">
              When a SAF folder is set as default (or chosen during install),
              Butler downloads and verifies the game in app-private storage,
              then automatically exports the entire game folder there with all
              subdirectories intact. Removing a folder releases app permission
              without deleting your files.
            </p>

            {safLocations.length === 0 ? (
              <div className="android-empty-box">
                <p className="android-muted">
                  No export folders saved yet. Tap &ldquo;Add location&rdquo; to
                  choose a folder with the Android file picker.
                </p>
              </div>
            ) : (
              <div className="android-upload-list">
                {safLocations.map((loc) => (
                  <div key={loc.uri} className="android-location-card">
                    <div className="android-location-head">
                      <div className="android-upload-info">
                        <div className="android-upload-name-wrap">
                          {loc.displayName}
                        </div>
                        <div className="android-muted android-uri-text">
                          {loc.uri}
                        </div>
                      </div>
                      <div className="android-status-tags">
                        {preferredDest === loc.uri ? (
                          <span className="android-status-badge installed">
                            Default auto-export
                          </span>
                        ) : loc.isDefault ? (
                          <span className="android-status-badge">
                            Saved export folder
                          </span>
                        ) : null}
                        {loc.valid ? (
                          <span className="android-status-badge valid">
                            Access OK
                          </span>
                        ) : (
                          <span className="android-status-badge error">
                            Permission revoked
                          </span>
                        )}
                      </div>
                    </div>

                    {!loc.valid && loc.validationMessage ? (
                      <p className="android-error-text">
                        {loc.validationMessage}
                      </p>
                    ) : null}

                    <div className="android-game-actions">
                      {preferredDest !== loc.uri && loc.valid ? (
                        <Button
                          icon="checkmark"
                          disabled={busy}
                          onClick={() =>
                            void handleSetDefault(loc.uri, loc.displayName)
                          }
                        >
                          Set as default
                        </Button>
                      ) : null}
                      {!loc.valid ? (
                        <Button
                          icon="folder-open"
                          disabled={busy}
                          onClick={() => void handleAddSaf()}
                        >
                          Re-select folder
                        </Button>
                      ) : null}
                      <Button
                        icon="delete"
                        disabled={busy}
                        onClick={() =>
                          void handleRemoveSaf(loc.uri, loc.displayName)
                        }
                      >
                        Remove
                      </Button>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </section>
        ) : null}
      </div>
    </Page>
  );
};

export default LocationsPage;
