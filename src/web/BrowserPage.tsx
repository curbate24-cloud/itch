import React, { useCallback, useEffect, useRef, useState } from "react";
import { actions } from "common/actions";
import { ambientTab, ambientWind } from "common/util/navigation";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import {
  dispatchTabLoadingStateChanged,
  dispatchTabPageUpdate,
} from "renderer/helpers/tab-utils";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";
import { useWatcher } from "renderer/hooks/useWatcher";
import BrowserBar from "renderer/pages/BrowserPage/BrowserBar";
import BrowserContext from "renderer/pages/BrowserPage/BrowserContext";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import { embeddedBrowser, type EmbeddedBrowserState } from "web/bridge";
import {
  areBrowserUrlsEquivalent,
  computeEmbeddedViewportBounds,
  isEmbeddedBrowserSuppressed,
  registerEmbeddedBrowserBackConsumer,
  resolveShowTargetUrl,
  subscribeEmbeddedBrowserOverlay,
} from "web/embedded-browser-state";
import {
  DEFAULT_ITCH_HOME_URL,
  ITCH_QUICK_LINKS,
  normalizeItchBrowserUrl,
} from "web/in-app-browser";
import { isAndroidNative } from "web/native-bridge";
import { sanitizeUserErrorMessage } from "web/reactors/downloads";

/**
 * Android/Web implementation of `src/renderer/pages/BrowserPage/index.tsx`.
 *
 * Preserves the exact original desktop layout:
 * - Single authentic `BrowserBar` (which renders `FiltersContainer` +
 *   `NavigationBar` with Back, Forward, Reload/Stop, green `https://` address
 *   bar, and `more_vert` menu) — zero duplicated navigation controls.
 * - Isolated per-tab native Android `WebView` mounted inside the content
 *   viewport slot (zero `@JavascriptInterface`, zero Capacitor bridge).
 * - Syncs WebView URLs and loading state back into Redux so tab history,
 *   Explore navigation, and multi-tab browsing remain strictly isolated.
 */
const BrowserPage = ({ visible }: MeatProps) => {
  const tab = useTab();
  const wind = ambientWind();
  const dispatch = useAppDispatch();
  const nativeAndroid = isAndroidNative();

  const sleepy = useAppSelector((rs) => ambientTab(rs, { tab }).sleepy);
  const routeUrl = useAppSelector(
    (rs) => ambientTab(rs, { tab }).location?.url
  );
  const currentResource = useAppSelector(
    (rs) => ambientTab(rs, { tab }).resource?.value
  );

  const resolvedRouteUrl =
    routeUrl && /^https?:\/\//i.test(routeUrl)
      ? normalizeItchBrowserUrl(routeUrl) ?? DEFAULT_ITCH_HOME_URL
      : DEFAULT_ITCH_HOME_URL;

  const viewportRef = useRef<HTMLDivElement | null>(null);
  const lastWebViewUrlRef = useRef<string | null>(null);
  const needsRouteLoadRef = useRef<boolean>(true);
  const pendingNavRef = useRef<{ url: string; startedAt: number } | null>(null);
  const webStateRef = useRef<EmbeddedBrowserState | null>(null);
  const visibilitySeqRef = useRef(0);

  const [error, setError] = useState<string | null>(null);
  const [overlayHidden, setOverlayHidden] = useState(() =>
    isEmbeddedBrowserSuppressed()
  );
  const [webState, setWebState] = useState<EmbeddedBrowserState>({
    tabId: tab,
    url: resolvedRouteUrl,
    title: "",
    loading: false,
    canGoBack: false,
    canGoForward: false,
    error: null,
    gameId: null,
    gameUrl: null,
    visible: false,
  });

  webStateRef.current = webState;

  const visibleRef = useRef(visible);
  visibleRef.current = visible;
  const overlayHiddenRef = useRef(overlayHidden);
  overlayHiddenRef.current = overlayHidden;
  const resolvedRouteUrlRef = useRef(resolvedRouteUrl);
  resolvedRouteUrlRef.current = resolvedRouteUrl;
  const currentResourceRef = useRef(currentResource);
  currentResourceRef.current = currentResource;

  // Mark that the native WebView must navigate when Redux changes this tab's URL
  // (e.g., clicking Explore, Back/Forward, typing in NavigationBar), even if
  // that change happens while the mobile drawer or a modal is open.
  const prevRouteUrlRef = useRef<string>(resolvedRouteUrl);
  if (!areBrowserUrlsEquivalent(prevRouteUrlRef.current, resolvedRouteUrl)) {
    prevRouteUrlRef.current = resolvedRouteUrl;
    if (!areBrowserUrlsEquivalent(lastWebViewUrlRef.current, resolvedRouteUrl)) {
      needsRouteLoadRef.current = true;
    }
  }

  useEffect(() => {
    return subscribeEmbeddedBrowserOverlay((hidden) => {
      setOverlayHidden(hidden);
    });
  }, []);

  const shouldShowNativeView = nativeAndroid && visible && !overlayHidden;

  // Wire authentic desktop NavigationBar Reload / Stop buttons directly to this
  // tab's isolated native WebView.
  useWatcher((w) => {
    w.on(actions.tabReloaded, async (_store, action) => {
      if (!nativeAndroid || !visibleRef.current) return;
      if (action.payload.wind !== wind || action.payload.tab !== tab) return;
      void embeddedBrowser.reload(tab).catch(() => {});
    });

    w.on(actions.tabStop, async (_store, action) => {
      if (!nativeAndroid || !visibleRef.current) return;
      if (action.payload.wind !== wind || action.payload.tab !== tab) return;
      void embeddedBrowser.stop(tab).catch(() => {});
    });
  });

  const getClampedViewportBounds = useCallback(() => {
    const el = viewportRef.current;
    if (!el) return null;
    return computeEmbeddedViewportBounds(
      el.getBoundingClientRect(),
      window.devicePixelRatio,
      { width: window.innerWidth, height: window.innerHeight }
    );
  }, []);

  // Keep this tab's native WebView bounds and visibility synchronized with its
  // exact viewport slot inside the desktop BrowserPage shell. Uses a monotonic
  // sequence guard so an async show() never resolves after switching away.
  const syncNativeViewport = useCallback(
    async (urlToLoad?: string) => {
      if (!nativeAndroid) return;
      const seq = ++visibilitySeqRef.current;
      if (!visibleRef.current || overlayHiddenRef.current) {
        await embeddedBrowser.hide(tab).catch(() => {});
        return;
      }
      const bounds = getClampedViewportBounds();
      if (!bounds) {
        await embeddedBrowser.hide(tab).catch(() => {});
        return;
      }
      if (urlToLoad) {
        pendingNavRef.current = { url: urlToLoad, startedAt: Date.now() };
        lastWebViewUrlRef.current = urlToLoad;
        needsRouteLoadRef.current = false;
      }
      try {
        await embeddedBrowser.show({
          tabId: tab,
          url: urlToLoad,
          ...bounds,
        });
        // If visibility flipped while awaiting the native call, immediately hide
        // this tab's WebView so it cannot appear over another screen.
        if (
          visibilitySeqRef.current !== seq ||
          !visibleRef.current ||
          overlayHiddenRef.current
        ) {
          await embeddedBrowser.hide(tab).catch(() => {});
        }
      } catch (err: any) {
        if (visibilitySeqRef.current === seq) {
          setError(
            sanitizeUserErrorMessage(
              err,
              "Could not display the embedded itch.io browser."
            )
          );
        }
      }
    },
    [nativeAndroid, tab, getClampedViewportBounds]
  );

  // Subscribe once per tab to native embedded WebView state events. Strictly
  // filters by tabId and ignores hidden/stale emissions so switching tabs or
  // leaving BrowserPage never cross-contaminates other tabs or replays old URLs.
  useEffect(() => {
    if (!nativeAndroid) return;
    let active = true;
    let listenerHandle: { remove: () => Promise<void> } | null = null;

    embeddedBrowser
      .addStateListener((next) => {
        if (!active) return;
        if (
          next.tabId !== tab ||
          !visibleRef.current ||
          overlayHiddenRef.current ||
          !next.visible
        ) {
          return;
        }
        setWebState(next);
        setError(next.error || null);
        dispatchTabLoadingStateChanged({ tab, dispatch }, next.loading);

        const cleanUrl =
          next.url && /^https?:\/\//i.test(next.url)
            ? normalizeItchBrowserUrl(next.url)
            : null;
        if (cleanUrl) {
          lastWebViewUrlRef.current = cleanUrl;
          const pending = pendingNavRef.current;
          if (pending && areBrowserUrlsEquivalent(cleanUrl, pending.url)) {
            pendingNavRef.current = null;
          }
          if (!areBrowserUrlsEquivalent(cleanUrl, resolvedRouteUrlRef.current)) {
            const isRedirect =
              pending !== null && Date.now() - pending.startedAt < 1500;
            prevRouteUrlRef.current = cleanUrl;
            resolvedRouteUrlRef.current = cleanUrl;
            dispatch(
              actions.evolveTab({
                wind,
                tab,
                url: cleanUrl,
                replace: isRedirect,
                fromWebContents: true,
              })
            );
          }
        }

        if (next.title) {
          dispatchTabPageUpdate({ tab, dispatch }, { label: next.title });
        }
        const prevResource = currentResourceRef.current;
        const desiredResource = next.gameId ? `games/${next.gameId}` : undefined;
        if (next.gameId && prevResource !== desiredResource) {
          dispatchTabPageUpdate(
            { tab, dispatch },
            { resource: desiredResource }
          );
        } else if (
          !next.gameId &&
          prevResource?.startsWith("games/") &&
          cleanUrl &&
          !next.loading
        ) {
          dispatchTabPageUpdate({ tab, dispatch }, { resource: "" });
        }
      })
      .then((handle) => {
        if (!active) {
          handle.remove().catch(() => {});
          return;
        }
        listenerHandle = handle;
      })
      .catch(() => {
        // Native plugin listener unavailable.
      });

    return () => {
      active = false;
      if (listenerHandle) {
        listenerHandle.remove().catch(() => {});
      }
    };
  }, [nativeAndroid, tab, wind, dispatch]);

  // Show/hide/resize this tab's native WebView whenever visibility, overlay
  // state, route URL, or container layout changes.
  useEffect(() => {
    if (!nativeAndroid) return;
    if (!shouldShowNativeView) {
      visibilitySeqRef.current += 1;
      void embeddedBrowser.hide(tab).catch(() => {});
      dispatchTabLoadingStateChanged({ tab, dispatch }, false);
      return;
    }

    const targetUrl = resolveShowTargetUrl({
      resolvedRouteUrl,
      lastWebViewUrl: lastWebViewUrlRef.current,
      forceInitialLoad: needsRouteLoadRef.current,
    });

    void syncNativeViewport(targetUrl);

    const el = viewportRef.current;
    const onGeometryChange = () => {
      if (
        !viewportRef.current ||
        !visibleRef.current ||
        overlayHiddenRef.current
      ) {
        return;
      }
      const bounds = getClampedViewportBounds();
      if (bounds) {
        void embeddedBrowser
          .updateBounds({ tabId: tab, ...bounds })
          .catch(() => {});
      } else {
        void embeddedBrowser.hide(tab).catch(() => {});
      }
    };

    const resizeObserver =
      typeof ResizeObserver !== "undefined" && el
        ? new ResizeObserver(onGeometryChange)
        : null;
    if (resizeObserver && el) {
      resizeObserver.observe(el);
    }
    window.addEventListener("resize", onGeometryChange);
    window.addEventListener("scroll", onGeometryChange, true);

    return () => {
      if (resizeObserver) {
        resizeObserver.disconnect();
      }
      window.removeEventListener("resize", onGeometryChange);
      window.removeEventListener("scroll", onGeometryChange, true);
    };
  }, [
    nativeAndroid,
    shouldShowNativeView,
    resolvedRouteUrl,
    tab,
    dispatch,
    syncNativeViewport,
    getClampedViewportBounds,
  ]);

  // Hide only this tab's native WebView on unmount and cancel pending show().
  useEffect(() => {
    if (!nativeAndroid) return;
    return () => {
      visibilitySeqRef.current += 1;
      void embeddedBrowser.hide(tab).catch(() => {});
    };
  }, [nativeAndroid, tab]);

  // Wire hardware Back press per tab so background tabs never steal back events.
  useEffect(() => {
    if (!nativeAndroid || !visible) return;
    return registerEmbeddedBrowserBackConsumer(() => {
      const state = webStateRef.current;
      if (visibleRef.current && !overlayHiddenRef.current && state?.canGoBack) {
        void embeddedBrowser.goBack(tab).catch(() => {});
        return true;
      }
      return false;
    }, tab);
  }, [nativeAndroid, visible, tab]);

  const navigateExternalFallback = useCallback(
    (rawTarget: string) => {
      const normalized = normalizeItchBrowserUrl(rawTarget);
      if (!normalized) {
        setError(
          "Only https:// itch.io addresses can load in the embedded browser."
        );
        return;
      }
      dispatch(actions.openInExternalBrowser({ url: normalized }));
    },
    [dispatch]
  );

  if (sleepy && !visible) {
    return null;
  }

  return (
    <Page>
      <BrowserBar />
      <div className="android-embedded-browser-shell">
        <div
          ref={viewportRef}
          className="android-embedded-browser-viewport"
          aria-label="Embedded itch.io browser"
        >
          {!nativeAndroid ? (
            <div className="android-browser-page">
              <section className="android-panel">
                <div className="android-panel-header">
                  <strong>
                    <Icon icon="earth" /> itch.io Browser
                  </strong>
                </div>
                <p className="android-note">
                  Embedded web browsing runs natively inside the Android app.
                  In desktop web preview mode, open itch.io links externally.
                </p>
                {error ? <p className="android-error-text">{error}</p> : null}
                <div className="android-browser-quicklinks">
                  {ITCH_QUICK_LINKS.map((link) => (
                    <Button
                      key={link.id}
                      icon={link.icon}
                      onClick={() => navigateExternalFallback(link.url)}
                    >
                      {link.label}
                    </Button>
                  ))}
                </div>
              </section>
            </div>
          ) : error && overlayHidden ? (
            <div className="android-browser-page">
              <p className="android-error-text">{error}</p>
            </div>
          ) : null}
        </div>
        <BrowserContext />
      </div>
    </Page>
  );
};

export default BrowserPage;
