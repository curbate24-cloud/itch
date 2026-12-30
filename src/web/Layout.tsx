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
import {
  closeContextMenu,
  getActiveContextMenu,
  resolveAndroidTopbarTitle,
  resolveMenuItemLabel,
  subscribeContextMenu,
  type ActiveContextMenu,
} from "./navigation-helpers";
import { toButlerProfile } from "./oauth-login-model";
import {
  setEmbeddedBrowserOverlayState,
  tryConsumeEmbeddedBrowserBack,
} from "./embedded-browser-state";
import {
  pickAutoRestoreProfile,
  readProfileSessionPrefs,
} from "./profile-session";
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

const AndroidContextMenuOverlay = ({
  menu,
  onClose,
  onDispatchAction,
}: {
  menu: ActiveContextMenu;
  onClose: () => void;
  onDispatchAction: (action: any) => void;
}) => {
  return (
    <div
      className="android-menu-overlay"
      role="dialog"
      aria-modal="true"
      aria-label={menu.title || "Menu"}
    >
      <button
        type="button"
        className="android-menu-backdrop"
        aria-label="Close menu"
        onClick={onClose}
      />
      <div className="android-menu-sheet" role="menu">
        {menu.title ? (
          <div className="android-menu-title">{menu.title}</div>
        ) : null}
        <div className="android-menu-items">
          {menu.template.map((item, idx) => {
            if (item.type === "separator") {
              return (
                <div
                  key={`sep-${idx}`}
                  className="android-menu-separator"
                  role="separator"
                />
              );
            }
            const label = resolveMenuItemLabel(item);
            if (!label) {
              return null;
            }
            const disabled = item.enabled === false;
            return (
              <button
                key={item.id || `item-${idx}`}
                type="button"
                role="menuitem"
                className="android-menu-item"
                disabled={disabled}
                onClick={() => {
                  if (disabled) return;
                  onClose();
                  if (item.action) {
                    onDispatchAction(item.action);
                  }
                }}
              >
                {label}
              </button>
            );
          })}
        </div>
        <button
          type="button"
          className="android-menu-cancel"
          onClick={onClose}
        >
          Cancel
        </button>
      </div>
    </div>
  );
};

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
  const historyLength = activeTabInstance?.history.length ?? 0;
  const currentIndex = activeTabInstance?.currentIndex ?? 0;
  const currentPage = activeTabInstance?.history[currentIndex];
  const currentUrl = currentPage?.url ?? "";
  const rawPageLabel = currentPage?.label;
  const pageLabel =
    typeof rawPageLabel === "string" ? rawPageLabel : undefined;
  const canGoBack = currentIndex > 0;
  const canGoForward = currentIndex >= 0 && currentIndex < historyLength - 1;
  const setupDone = useAppSelector((rs) => rs.setup.done);
  const profile = useAppSelector((rs) => rs.profile.profile);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [contextMenu, setContextMenu] = useState<ActiveContextMenu | null>(() =>
    getActiveContextMenu()
  );
  const nativeAndroid = isAndroidNative();
  const profileRef = useRef(profile);
  profileRef.current = profile;
  const restoredSessionRef = useRef<string | null>(null);
  const autoRestoreAttemptedRef = useRef(false);

  useEffect(() => {
    return subscribeContextMenu((menu) => setContextMenu(menu));
  }, []);

  // Hide the native Android embedded WebView whenever any HTML overlay
  // (modal dialog, mobile drawer, or context menu) is active.
  useEffect(() => {
    setEmbeddedBrowserOverlayState({
      hasModal,
      drawerOpen,
      menuOpen: Boolean(contextMenu),
    });
  }, [hasModal, drawerOpen, contextMenu]);

  // Close mobile drawer and menus whenever the user navigates to a new page/tab.
  useEffect(() => {
    setDrawerOpen(false);
    closeContextMenu();
  }, [activeTabId, currentUrl, currentIndex]);

  // Restore active session on Activity recreation or cold start:
  // 1. Respect explicit sign-out so "Change user / Sign out" stays on GateScene.
  // 2. Reuse in-memory OAuth status after Activity rotation/recreation.
  // 3. Otherwise query Butler's Profile.List and restore lastActiveProfileId
  //    (or most recent profile) via Profile.UseSavedLogin — zero tokens in JS/localStorage.
  useEffect(() => {
    if (!nativeAndroid || !setupDone || profile) {
      return;
    }
    const prefs = readProfileSessionPrefs();
    if (prefs.explicitlyLoggedOut) {
      return;
    }
    let cancelled = false;
    (async () => {
      try {
        const status = await oauth.getStatus();
        if (cancelled) {
          return;
        }
        if (status.phase === "SUCCEEDED" && status.profile) {
          const key = status.sessionId || `profile-${status.profile.id}`;
          if (restoredSessionRef.current !== key) {
            restoredSessionRef.current = key;
            dispatch(
              actions.loginSucceeded({
                profile: toButlerProfile(status.profile),
              })
            );
          }
          return;
        }
      } catch {
        // Fall through to saved-profile restoration from Butler.
      }

      if (cancelled || autoRestoreAttemptedRef.current) {
        return;
      }
      autoRestoreAttemptedRef.current = true;
      try {
        const res = await androidBridge.butlerdCall<{ profiles?: any[] }>(
          "Profile.List",
          {}
        );
        if (cancelled) {
          return;
        }
        const chosen = pickAutoRestoreProfile(res?.profiles ?? [], prefs);
        if (chosen) {
          dispatch(actions.useSavedLogin({ profile: chosen }));
        }
      } catch {
        // LoginScreen remains visible and surfaces any honest error.
      }
    })();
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

  const handleGoForward = useCallback(() => {
    if (activeTabId && canGoForward) {
      dispatch(actions.tabGoForward({ wind, tab: activeTabId }));
    }
  }, [activeTabId, canGoForward, dispatch, wind]);

  const handleOpenUserMenu = useCallback(
    (e: React.MouseEvent<HTMLButtonElement>) => {
      dispatch(
        actions.openUserMenu({
          wind,
          clientX: e.clientX,
          clientY: e.clientY,
        })
      );
    },
    [dispatch, wind]
  );

  // Hardware / gesture Back button priority: modal -> menu -> drawer -> tab history -> exit.
  useEffect(() => {
    if (!nativeAndroid) {
      return;
    }
    return registerAndroidBackHandler(() => {
      const action = resolveBackAction({
        hasModal,
        menuOpen: Boolean(contextMenu),
        drawerOpen,
        canGoBack,
      });
      switch (action) {
        case "close_modal":
          dispatch(actions.closeModal({ wind }));
          return true;
        case "close_menu":
          closeContextMenu();
          return true;
        case "close_drawer":
          setDrawerOpen(false);
          return true;
        case "go_back":
          if (
            /^https?:\/\//i.test(currentUrl) &&
            tryConsumeEmbeddedBrowserBack(activeTabId)
          ) {
            return true;
          }
          handleGoBack();
          return true;
        case "exit":
        default:
          return false;
      }
    });
  }, [
    nativeAndroid,
    hasModal,
    contextMenu,
    drawerOpen,
    canGoBack,
    currentUrl,
    activeTabId,
    dispatch,
    wind,
    handleGoBack,
  ]);

  const devInspectHub = shouldInspectHubScene();
  const showHub = (setupDone && Boolean(profile)) || devInspectHub;
  const topbarTitle = resolveAndroidTopbarTitle(currentUrl, pageLabel);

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
            <button
              type="button"
              className="android-mobile-icon-btn"
              aria-label="Go forward"
              disabled={!canGoForward}
              onClick={handleGoForward}
            >
              <Icon icon="arrow-right" />
            </button>
            <span className="android-mobile-title">{topbarTitle}</span>
            <button
              type="button"
              className="android-mobile-icon-btn"
              aria-label="Account and actions menu"
              onClick={handleOpenUserMenu}
            >
              <Icon icon="more_vert" />
            </button>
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
      {contextMenu ? (
        <AndroidContextMenuOverlay
          menu={contextMenu}
          onClose={closeContextMenu}
          onDispatchAction={(action) => dispatch(action)}
        />
      ) : null}
      {wind === "root" ? <StatusBar /> : null}
      {hasModal ? null : <HintTooltip />}
      <NonLocalIndicator />
    </div>
  );
};

export default Layout;
