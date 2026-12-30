import React, { useCallback, useEffect, useRef, useState } from "react";
import { actions } from "common/actions";
import { ambientTab, ambientWind } from "common/util/navigation";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import IconButton from "renderer/basics/IconButton";
import { dispatchTabPageUpdate } from "renderer/helpers/tab-utils";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";
import BrowserBar from "renderer/pages/BrowserPage/BrowserBar";
import BrowserContext from "renderer/pages/BrowserPage/BrowserContext";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import { embeddedBrowser, type EmbeddedBrowserState } from "web/bridge";
import {
  computeEmbeddedViewportBounds,
  isEmbeddedBrowserSuppressed,
  registerEmbeddedBrowserBackConsumer,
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
 * Preserves the original desktop layout:
 * - Same `Page`, `BrowserBar`, and bottom `BrowserContext` game action bar
 *   (`StandardGameCover`, `GameStats`, `MainAction`, Add to Collection, Manage).
 * - On native Android, mounts an isolated native `WebView` directly inside the
 *   main content viewport slot (zero `@JavascriptInterface`, zero Capacitor bridge).
 * - Automatically hides the native WebView whenever a modal, mobile drawer,
 *   context menu, or non-browser tab is active.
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
  const lastNavigatedUrlRef = useRef<string>(resolvedRouteUrl);
  const webStateRef = useRef<EmbeddedBrowserState | null>(null);
  const visibilitySeqRef = useRef(0);

  const [address, setAddress] = useState(resolvedRouteUrl);
  const [addressFocused, setAddressFocused] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [overlayHidden, setOverlayHidden] = useState(() =>
    isEmbeddedBrowserSuppressed()
  );
  const [webState, setWebState] = useState<EmbeddedBrowserState>({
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
  const addressFocusedRef = useRef(addressFocused);
  addressFocusedRef.current = addressFocused;
  const currentResourceRef = useRef(currentResource);
  currentResourceRef.current = currentResource;

  useEffect(() => {
    return subscribeEmbeddedBrowserOverlay((hidden) => {
      setOverlayHidden(hidden);
    });
  }, []);

  const activeUrl = webState.url || resolvedRouteUrl;
  const shouldShowNativeView = nativeAndroid && visible && !overlayHidden;

  // Keep native WebView bounds synchronized with the exact viewport slot inside
  // the desktop BrowserPage shell. Uses a monotonic sequence guard so an async
  // show() never resolves after the user switches to Explore/Library/Downloads.
  const syncNativeViewport = useCallback(
    async (urlToLoad?: string) => {
      if (!nativeAndroid) return;
      const seq = ++visibilitySeqRef.current;
      if (!visibleRef.current || overlayHiddenRef.current) {
        await embeddedBrowser.hide().catch(() => {});
        return;
      }
      const el = viewportRef.current;
      if (!el) {
        await embeddedBrowser.hide().catch(() => {});
        return;
      }
      const bounds = computeEmbeddedViewportBounds(
        el.getBoundingClientRect(),
        window.devicePixelRatio
      );
      if (!bounds) {
        await embeddedBrowser.hide().catch(() => {});
        return;
      }
      try {
        await embeddedBrowser.show({
          url: urlToLoad,
          ...bounds,
        });
        // If visibility flipped while awaiting the native call, immediately hide
        // so the WebView cannot appear on top of another app screen.
        if (
          visibilitySeqRef.current !== seq ||
          !visibleRef.current ||
          overlayHiddenRef.current
        ) {
          await embeddedBrowser.hide().catch(() => {});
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
    [nativeAndroid]
  );

  // Subscribe once per tab to native embedded WebView state events. Strictly
  // ignores hidden/stale emissions so switching away from BrowserPage never
  // replays the last WebView URL, title, or game resource over app navigation.
  useEffect(() => {
    if (!nativeAndroid) return;
    let active = true;
    let listenerHandle: { remove: () => Promise<void> } | null = null;

    embeddedBrowser
      .addStateListener((next) => {
        if (!active) return;
        if (!visibleRef.current || overlayHiddenRef.current || !next.visible) {
          return;
        }
        setWebState(next);
        setError(next.error || null);
        if (next.url && !addressFocusedRef.current) {
          setAddress(next.url);
          lastNavigatedUrlRef.current = next.url;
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
          next.url &&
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
  }, [nativeAndroid, tab, dispatch]);

  // Show/hide/resize native WebView whenever visibility, overlay state, or
  // container layout changes (including BrowserContext bar appearing/hiding!).
  useEffect(() => {
    if (!nativeAndroid) return;
    if (!shouldShowNativeView) {
      visibilitySeqRef.current += 1;
      void embeddedBrowser.hide().catch(() => {});
      return;
    }

    const initialTarget =
      lastNavigatedUrlRef.current !== resolvedRouteUrl
        ? resolvedRouteUrl
        : undefined;
    if (initialTarget) {
      lastNavigatedUrlRef.current = initialTarget;
    }

    void syncNativeViewport(initialTarget);

    const el = viewportRef.current;
    const onGeometryChange = () => {
      if (
        !viewportRef.current ||
        !visibleRef.current ||
        overlayHiddenRef.current
      ) {
        return;
      }
      const bounds = computeEmbeddedViewportBounds(
        viewportRef.current.getBoundingClientRect(),
        window.devicePixelRatio
      );
      if (bounds) {
        void embeddedBrowser.updateBounds(bounds).catch(() => {});
      } else {
        void embeddedBrowser.hide().catch(() => {});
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
    syncNativeViewport,
  ]);

  // Hide native view on unmount / tab switch and cancel any pending show().
  useEffect(() => {
    if (!nativeAndroid) return;
    return () => {
      visibilitySeqRef.current += 1;
      void embeddedBrowser.hide().catch(() => {});
    };
  }, [nativeAndroid]);

  // Wire hardware Back press to unwind embedded WebView history first.
  useEffect(() => {
    if (!nativeAndroid || !visible) return;
    return registerEmbeddedBrowserBackConsumer(() => {
      const state = webStateRef.current;
      if (visibleRef.current && !overlayHiddenRef.current && state?.canGoBack) {
        void embeddedBrowser.goBack().catch(() => {});
        return true;
      }
      return false;
    });
  }, [nativeAndroid, visible]);

  const navigateEmbedded = useCallback(
    async (rawTarget: string) => {
      setError(null);
      const normalized = normalizeItchBrowserUrl(rawTarget);
      if (!normalized) {
        setError(
          "Only https:// itch.io addresses can load in the embedded browser."
        );
        return;
      }
      setAddress(normalized);
      lastNavigatedUrlRef.current = normalized;

      if (!nativeAndroid) {
        dispatch(actions.openInExternalBrowser({ url: normalized }));
        return;
      }

      dispatch(
        actions.evolveTab({
          wind,
          tab,
          url: normalized,
          replace: true,
        })
      );
      try {
        await embeddedBrowser.loadUrl(normalized);
        await syncNativeViewport();
      } catch (err: any) {
        setError(
          sanitizeUserErrorMessage(
            err,
            "Could not load this itch.io page."
          )
        );
      }
    },
    [dispatch, nativeAndroid, syncNativeViewport, tab, wind]
  );

  const handleBack = useCallback(() => {
    if (nativeAndroid && webState.canGoBack) {
      void embeddedBrowser.goBack().catch(() => {});
      return;
    }
    dispatch(actions.tabGoBack({ wind, tab }));
  }, [dispatch, nativeAndroid, tab, webState.canGoBack, wind]);

  const handleForward = useCallback(() => {
    if (nativeAndroid && webState.canGoForward) {
      void embeddedBrowser.goForward().catch(() => {});
      return;
    }
    dispatch(actions.tabGoForward({ wind, tab }));
  }, [dispatch, nativeAndroid, tab, webState.canGoForward, wind]);

  const handleReloadOrStop = useCallback(() => {
    if (!nativeAndroid) return;
    if (webState.loading) {
      void embeddedBrowser.stop().catch(() => {});
    } else {
      void embeddedBrowser.reload().catch(() => {});
    }
  }, [nativeAndroid, webState.loading]);

  if (sleepy && !visible) {
    return null;
  }

  return (
    <Page>
      <div className="android-embedded-browser-shell">
        <div className="android-embedded-browser-bar">
          <IconButton
            icon="arrow-left"
            hint="Back"
            disabled={!nativeAndroid || !webState.canGoBack}
            onClick={handleBack}
          />
          <IconButton
            icon="arrow-right"
            hint="Forward"
            disabled={!nativeAndroid || !webState.canGoForward}
            onClick={handleForward}
          />
          <IconButton
            icon={webState.loading ? "cross" : "repeat"}
            hint={webState.loading ? "Stop" : "Reload"}
            disabled={!nativeAndroid}
            onClick={handleReloadOrStop}
          />
          <form
            className="android-embedded-address-form"
            onSubmit={(e) => {
              e.preventDefault();
              void navigateEmbedded(address);
            }}
          >
            <input
              type="url"
              className="android-embedded-address-input"
              aria-label="itch.io page URL"
              placeholder="https://itch.io/"
              value={address}
              onFocus={() => setAddressFocused(true)}
              onBlur={() => setAddressFocused(false)}
              onChange={(e) => setAddress(e.target.value)}
            />
          </form>
          <IconButton
            icon="open"
            hint="Open in external browser"
            onClick={() =>
              dispatch(actions.openInExternalBrowser({ url: activeUrl }))
            }
          />
          <BrowserBar />
        </div>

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
                      onClick={() => void navigateEmbedded(link.url)}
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
