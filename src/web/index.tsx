// Standalone browser entry point for the original itch.io React + Redux UI.
// Zero Electron imports and zero Node.js runtime dependencies.

// Minimal browser shim for `setImmediate` (used by `src/common/util/watcher.ts`).
if (typeof (globalThis as any).setImmediate !== "function") {
  (globalThis as any).setImmediate = (
    fn: (...args: any[]) => void,
    ...args: any[]
  ) => window.setTimeout(() => fn(...args), 0);
}

// Minimal browser shim for `window.process` so shared modules reading
// `process.platform` or `process.env` work identically to the Electron preload.
if (typeof (globalThis as any).process === "undefined") {
  const isAndroid =
    typeof navigator !== "undefined" && /android/i.test(navigator.userAgent);
  (globalThis as any).process = {
    platform: isAndroid ? "android" : "browser",
    env: {
      NODE_ENV: process.env.NODE_ENV,
    },
  };
}

import React from "react";
import { createRoot, Root } from "react-dom/client";
import { Provider } from "react-redux";
import { actions } from "common/actions";
import { ExtendedWindow } from "common/types";
import App from "renderer/App";
import { rendererLogger } from "renderer/logger";
import store from "web/store";
import { loadInitialLocales } from "web/reactors";
import { itchPlatform } from "web/platform";
import { ButlerUnavailableError } from "web/errors";
import { androidBridge, isAndroidNative } from "web/native-bridge";
import { configureNativeShell, hideNativeSplash } from "web/native-shell";
import { saf } from "web/bridge";
import "./android-mobile.css";

declare const __APP_VERSION__: string;
declare const __ANDROID_DEBUG_SAF__: boolean;

let appRoot: Root | null = null;

function render(RealApp: typeof App) {
  document.body.classList.remove("loading");
  const appNode = document.querySelector("#app");
  if (!appNode) {
    return;
  }

  appRoot = createRoot(appNode);
  appRoot.render(
    <Provider store={store}>
      <RealApp />
    </Provider>
  );
}

window.addEventListener("beforeunload", () => {
  if (appRoot) {
    appRoot.unmount();
    appRoot = null;
  }
});

async function start() {
  // TEMPORARY (Phase 3F.2 verification): expose the real exported `saf` bridge
  // only in Android debug APK builds (`--android-debug`). Completely compiled
  // out when `__ANDROID_DEBUG_SAF__` is false (all production/release builds).
  // Attached inside `start()` after `web/bridge` and `web/native-bridge` have
  // finished initializing. Remove after Phase 3F.2 sign-off.
  if (
    typeof __ANDROID_DEBUG_SAF__ === "boolean" &&
    __ANDROID_DEBUG_SAF__ &&
    isAndroidNative() &&
    typeof window !== "undefined"
  ) {
    (window as unknown as { __safTest?: typeof saf }).__safTest = saf;
  }

  await configureNativeShell();

  const extWindow = window as unknown as ExtendedWindow;
  extWindow.windSpec = {
    wind: "root",
    role: "main",
  };

  const version =
    typeof __APP_VERSION__ === "string" ? __APP_VERSION__ : "0.0.0";
  const detectedPlatform = itchPlatform();
  const isAndroid = detectedPlatform === "android";

  store.dispatch(
    actions.systemAssessed({
      system: {
        appName: "itch",
        appVersion: version,
        platform: detectedPlatform,
        arch: "",
        macos: false,
        windows: false,
        linux: false,
        sniffedLanguage: navigator.language || "en",
        homePath: "",
        userDataPath: "",
        quitting: false,
        locationScanProgress: null,
      },
    })
  );

  // Open the single root window tab. Start on `itch://new-tab` so dev-only
  // `?scene=hub` shows real navigation shortcuts and an authentic page with
  // no fake user, library, or download data.
  store.dispatch(
    actions.windOpened({
      wind: "root",
      role: "main",
      nativeId: 1,
      initialURL: "itch://new-tab",
    })
  );

  // Load real upstream locale files (locales.json + en.json + browser lang).
  await loadInitialLocales(store, rendererLogger);

  if (isAndroidNative()) {
    try {
      const status = await androidBridge.butlerStart();
      const versionInfo = await androidBridge.butlerdCall<{
        version: string;
        versionString: string;
      }>("Version.Get", {});
      store.dispatch(
        actions.setupStatus({
          icon: "check",
          message: versionInfo?.versionString || status.versionString || "",
        })
      );
      store.dispatch(actions.setupDone({}));
    } catch (err: any) {
      const message =
        err?.message || "Failed to start bundled Android Butler daemon.";
      store.dispatch(
        actions.setupStatus({
          icon: "error",
          message,
          rawError: {
            message,
            stack: err?.stack,
          },
          log: message,
        })
      );
    }
  } else {
    // Report honestly that Butler is not connected in the standalone browser build.
    const butlerError = new ButlerUnavailableError("setup");
    store.dispatch(
      actions.setupStatus({
        icon: "error",
        message: butlerError.message,
        rawError: {
          message: butlerError.message,
          stack: butlerError.stack,
        },
        log: isAndroid
          ? "Android Butler daemon is unavailable in this environment."
          : "Standalone browser build running without Electron or Butler daemon.",
      })
    );
  }

  // Enable in-app browser on native Android (backed by EmbeddedBrowserController).
  // Keep disabled in non-Android browser builds where cross-origin iframes are blocked.
  store.dispatch(
    actions.updatePreferences({ disableBrowser: !isAndroidNative() })
  );

  render(App);
  await hideNativeSplash();
}

start().catch(async (e) => {
  await hideNativeSplash();
  document.body.classList.remove("loading");
  const node = document.querySelector("#app");
  if (node) {
    node.textContent = `itch web renderer failed to start: ${e}`;
  }
});

// Catch unhandled form submissions that would navigate the page away.
document.addEventListener("submit", (event) => {
  if (event.defaultPrevented) {
    return;
  }
  console.error("Unhandled form submission intercepted:", event.target);
  event.preventDefault();
});
