import classNames from "classnames";
import { actions } from "common/actions";
import { ambientWind } from "common/util/navigation";
import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import HintTooltip from "renderer/App/HintTooltip";
import NonLocalIndicator from "renderer/App/Layout/NonLocalIndicator";
import StatusBar from "renderer/App/Layout/StatusBar";
import Icon from "renderer/basics/Icon";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { ProfileProvider } from "renderer/hooks/useProfile";
import GateScene from "renderer/scenes/GateScene";
import HubScene from "renderer/scenes/HubScene";
import styles from "renderer/App/Layout/Layout.module.css";
import { oauth } from "./bridge";
import { androidBridge, isAndroidNative } from "./native-bridge";
import { registerAndroidBackHandler } from "./native-shell";
import { toButlerProfile } from "./oauth-login-model";
import { createForegroundResumer, resolveBackAction } from "./session-lifecycle";

/**
 * Dev-only inspection flag allowing `HubScene` to be rendered directly with
 * genuine empty / signed-out state (no fake profile, session, or library).
 * Completely compiled out when `NODE_ENV === "production"`.
 */
function shouldInspectHubScene(): boolean {
  if (process.env.NODE_ENV === "production") {
    return false;
  }
  return new URLSearchParams(window.location.search).get("scene") === "hub";
}

const Layout = () => {
  const dispatch = useAppDispatch();
  const wind = ambientWind();
  const maximized = useAppSelector(
    (rs) => rs.winds[wind]?.native.maximized ?? false
  );
  const hasModal = useAppSelector(
    (rs) => (rs.winds[wind]?.modals.length ?? 0) > 0
  );
  const activeTabId = useAppSelector(
    (rs) => rs.winds[wind]?.navigation.tab ?? ""
  );
  const activeTabInstance = useAppSelector((rs) =>
    activeTabId ? rs.winds[wind]?.tabInstances[activeTabId] : undefined
  );
  const currentUrl =
    activeTabInstance?.history[activeTabInstance.currentIndex]?.url ?? "";
  const canGoBack = (activeTabInstance?.currentIndex ?? 0) > 0;
  const setupDone = useAppSelector((rs) => rs.setup.done);
  const profile = useAppSelector((rs) => rs.profile.profile);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const nativeAndroid = isAndroidNative();
  const profileRef = useRef(profile);
  profileRef.current = profile;
  const restoredSessionRef = useRef<string | null>(null);

  // Close mobile drawer whenever the user navigates to a new page/tab.
  useEffect(() => {
    setDrawerOpen(false);
  }, [activeTabId, currentUrl]);

  // Restore in-memory authenticated session after Android Activity rotation/recreation.
  // Never calls Profile.UseSavedLogin and remains unauthenticated after cold process restart.
  useEffect(() => {
    if (!nativeAndroid || !setupDone || profile) {
      return;
    }
    let cancelled = false;
    oauth
      .getStatus()
      .then((status) => {
        if (cancelled || status.phase !== "SUCCEEDED" || !status.profile) {
          return;
        }
        const key = status.sessionId || `profile-${status.profile.id}`;
        if (restoredSessionRef.current === key) {
          return;
        }
        restoredSessionRef.current = key;
        dispatch(
          actions.loginSucceeded({
            profile: toButlerProfile(status.profile),
          })
        );
      })
      .catch(() => {
        // LoginScreen handles any honest status error.
      });
    return () => {
      cancelled = true;
    };
  }, [nativeAndroid, setupDone, profile, dispatch]);

  // Coordinate quiet Butler health check + download refresh when returning to foreground.
  const resumeCoordinator = useMemo(
    () =>
      createForegroundResumer({
        healthCheck: () => androidBridge.butlerHealthCheck(5_000),
        restartButler: () => androidBridge.butlerRestart(),
        isAuthenticated: () => profileRef.current !== null,
        refreshDownloads: () => {
          dispatch(actions.refreshDownloads({}));
        },
        onError: (err) => {
          const message =
            err instanceof Error
              ? err.message
              : "Could not reconnect to background service.";
          dispatch(actions.statusMessage({ message }));
        },
      }),
    [dispatch]
  );

  useEffect(() => {
    if (!nativeAndroid || !setupDone) {
      return;
    }
    const onVisibilityChange = () => {
      if (document.visibilityState === "visible") {
        void resumeCoordinator();
      }
    };
    document.addEventListener("visibilitychange", onVisibilityChange);
    return () => {
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }, [nativeAndroid, setupDone, resumeCoordinator]);

  const handleGoBack = useCallback(() => {
    if (activeTabId && canGoBack) {
      dispatch(actions.tabGoBack({ wind, tab: activeTabId }));
    }
  }, [activeTabId, canGoBack, dispatch, wind]);

  // Hardware / gesture Back button priority: modal -> drawer -> tab history -> exit.
  useEffect(() => {
    if (!nativeAndroid) {
      return;
    }
    return registerAndroidBackHandler(() => {
      const action = resolveBackAction({
        hasModal,
        drawerOpen,
        canGoBack,
      });
      switch (action) {
        case "close_modal":
          dispatch(actions.closeModal({ wind }));
          return true;
        case "close_drawer":
          setDrawerOpen(false);
          return true;
        case "go_back":
          handleGoBack();
          return true;
        case "exit":
        default:
          return false;
      }
    });
  }, [nativeAndroid, hasModal, drawerOpen, canGoBack, dispatch, wind, handleGoBack]);

  const devInspectHub = shouldInspectHubScene();
  const showHub = (setupDone && Boolean(profile)) || devInspectHub;

  let scene: React.ReactNode;
  if (setupDone && profile) {
    scene = (
      <ProfileProvider value={profile}>
        <HubScene />
      </ProfileProvider>
    );
  } else if (devInspectHub) {
    // Renders the authentic HubScene shell with NO ProfileProvider and NO fake
    // profile. Pages that require an authenticated profile will hit their real
    // MeatBoundary error state honestly.
    scene = <HubScene />;
  } else {
    scene = <GateScene />;
  }

  return (
    <div
      className={classNames(
        styles.layout,
        maximized && styles.maximized,
        "android-mobile-shell"
      )}
    >
      {showHub ? (
        <>
          <header className="android-mobile-topbar" aria-label="Navigation bar">
            <button
              type="button"
              className="android-mobile-icon-btn"
              aria-label={drawerOpen ? "Close menu" : "Open menu"}
              aria-expanded={drawerOpen}
              onClick={() => setDrawerOpen((prev) => !prev)}
            >
              <Icon icon={drawerOpen ? "cross" : "menu"} />
            </button>
            <button
              type="button"
              className="android-mobile-icon-btn"
              aria-label="Go back"
              disabled={!canGoBack}
              onClick={handleGoBack}
            >
              <Icon icon="arrow-left" />
            </button>
            <span className="android-mobile-title">itch</span>
          </header>
          <div
            className="android-hub-shell"
            data-drawer-open={drawerOpen ? "true" : "false"}
          >
            {scene}
            {drawerOpen ? (
              <button
                type="button"
                className="android-drawer-backdrop"
                aria-label="Close navigation drawer"
                onClick={() => setDrawerOpen(false)}
              />
            ) : null}
          </div>
        </>
      ) : (
        scene
      )}
      {wind === "root" ? <StatusBar /> : null}
      {hasModal ? null : <HintTooltip />}
      <NonLocalIndicator />
    </div>
  );
};

export default Layout;
