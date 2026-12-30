import { actions } from "common/actions";
import type { Profile } from "common/butlerd/messages";
import { Logger } from "common/logger";
import { I18nResources, Modal, Store } from "common/types";
import uuid from "common/util/uuid";
import { Watcher } from "common/util/watcher";
import {
  ButlerUnavailableError,
  UnsupportedInBrowserError,
} from "../errors";
import { embeddedBrowser } from "../bridge";
import { androidBridge, isAndroidNative } from "../native-bridge";
import {
  recordActiveProfileLogin,
  recordExplicitLogout,
  recordProfileForgotten,
} from "../profile-session";
import {
  advanceAuthEpoch,
  getAuthEpoch,
  isEpochCurrent,
} from "../session-lifecycle";
import {
  buildAndroidGameContextMenuTemplate,
  buildAndroidUserMenuTemplate,
  buildHistoryMenuTemplate,
  computeBackIndex,
  computeForwardIndex,
  computeTargetHistoryIndex,
  filterAndroidContextTemplate,
  showContextMenu,
} from "../navigation-helpers";
import {
  addSafLocation,
  defaultSafLocationsDeps,
  isValidSafContentUri,
  removeSafLocation,
  type SafLocationsDeps,
} from "../saf-locations";
import {
  refreshAndroidCaves,
  refreshAndroidDownloads,
  registerAndroidDownloadReactors,
  resetDownloadsOnLogout,
} from "./downloads";
import { registerAndroidDialogAndLaunchReactors } from "./dialogs";

/**
 * Classification of upstream `src/main/reactors/*` for the Android/Capacitor port:
 *
 * SAFE IN BROWSER RUNTIME (implemented below):
 * - locales / i18n: loads real JSON locale bundles via fetch() from /static/locales/
 * - navigation (single-window tab mode; opensInWindow routes into root tabs)
 * - tabs (newTab, focusNthTab, showPreviousTab, showNextTab)
 * - modals (in-memory modal promise resolution)
 * - openInExternalBrowser (window.open with noopener,noreferrer)
 *
 * REQUIRES NATIVE ANDROID / BUTLER SERVICE (explicitly deferred to Phase 2+):
 * - setup, broth, self-update, updater -> bundled ARM64 libbutler.so + APK updates
 * - login, profile, tab-save, url -> butlerd + Chrome Custom Tabs OAuth + CookieManager
 * - commons, bundles, purchases, game-updates -> butlerd RPC service
 * - downloads/*, install-locations, silent-location-scan -> butlerd Foreground Service
 * - tasks/*, queue-launch, launch/* -> GameActivity (WebViewAssetLoader) & ApkInstallerPlugin
 * - clipboard, notifications, proxy -> Capacitor plugins
 * - winds (multi-window), web-contents, context-menu, menu, tray, open-at-login -> mobile UI/stripped
 * - steam/*, upload/* -> desktop-only / deferred
 */

const fallbackLang = "en";
const modalResolves: Record<string, ((value: any) => void) | undefined> = {};

async function loadLocale(store: Store, logger: Logger, lang: string) {
  let target = lang;
  let res = await fetch(`/static/locales/${encodeURIComponent(target)}.json`);
  if (!res.ok && target.length > 2) {
    target = target.substring(0, 2);
    res = await fetch(`/static/locales/${encodeURIComponent(target)}.json`);
  }
  if (!res.ok) {
    logger.warn(`Could not load locale "${lang}" (HTTP ${res.status})`);
    return;
  }
  const resources = (await res.json()) as I18nResources;
  store.dispatch(actions.localeLoaded({ lang: target, resources }));
}

function applyLanguage(store: Store) {
  const rs = store.getState();
  const lang = rs.preferences.lang || rs.system.sniffedLanguage || fallbackLang;
  const loaded = rs.i18n.strings[lang] || rs.i18n.strings[lang.substring(0, 2)];
  if (lang === rs.i18n.lang && loaded) {
    return;
  }
  store.dispatch(actions.languageChanged({ lang }));
}

export async function loadInitialLocales(store: Store, logger: Logger) {
  try {
    const configRes = await fetch("/static/locales.json");
    if (configRes.ok) {
      const config = await configRes.json();
      store.dispatch(actions.localesConfigLoaded(config));
    }
  } catch (e) {
    logger.warn(`Failed to fetch locales.json: ${e}`);
  }

  // Always load English fallback from the real upstream locale file
  await loadLocale(store, logger, fallbackLang);

  const preferred = store.getState().preferences.lang;
  const sniffed = store.getState().system.sniffedLanguage;
  const desired = preferred || sniffed || fallbackLang;
  if (!desired.startsWith(fallbackLang)) {
    await loadLocale(store, logger, desired);
  }
}

function registerLocaleReactors(watcher: Watcher, logger: Logger) {
  watcher.on(actions.languageChanged, async (store, action) => {
    const { lang } = action.payload;
    if (!lang.startsWith(fallbackLang) && !store.getState().i18n.strings.en) {
      await loadLocale(store, logger, fallbackLang);
    }
    await loadLocale(store, logger, lang);
  });

  watcher.on(actions.reloadLocales, async (store) => {
    await loadLocale(store, logger, store.getState().i18n.lang);
  });

  watcher.on(actions.updatePreferences, async (store, action) => {
    if (action.payload.lang !== undefined) {
      applyLanguage(store);
    }
  });
}

function registerModalReactors(watcher: Watcher) {
  watcher.on(actions.closeModal, async (store, outerAction) => {
    const { wind, action, id } = outerAction.payload;
    const modals = store.getState().winds[wind]?.modals ?? [];
    let modal: Modal | undefined = modals[0];
    if (id) {
      modal = modals.find((m) => m.id === id);
      if (!modal) {
        return;
      }
    }

    let response: any = null;
    if (action) {
      if (Array.isArray(action)) {
        for (const a of action) {
          store.dispatch(a);
        }
      } else {
        store.dispatch(action);
        if (action.type === "modalResponse") {
          response = action.payload;
        }
      }
    }

    const modalId = modal ? modal.id : id;
    if (!modalId) {
      return;
    }

    store.dispatch(
      actions.modalClosed({
        wind,
        id: modalId,
        response,
      })
    );
  });

  watcher.on(actions.modalClosed, async (_store, outerAction) => {
    const { id, response } = outerAction.payload;
    if (!id) {
      return;
    }
    const resolve = modalResolves[id];
    if (resolve) {
      delete modalResolves[id];
      resolve(response);
    }
  });
}

function registerNavigationReactors(watcher: Watcher) {
  watcher.on(actions.navigate, async (store, action) => {
    const { url, resource, wind, background, replace } = action.payload;
    const rs = store.getState();
    const windState = rs.winds[wind];
    if (!windState) {
      return;
    }

    if (/^mailto:/i.test(url)) {
      window.open(url, "_blank", "noopener,noreferrer");
      return;
    }

    const multiTab = rs.preferences.enableTabs && wind === "root";
    if (multiTab && (background || url === "itch://new-tab")) {
      const tab = uuid();
      store.dispatch(
        actions.tabOpened({ wind, tab, url, resource, background })
      );
      if (!background) {
        store.dispatch(actions.tabFocused({ wind, tab }));
      }
      return;
    }

    // Single-window mobile mode: routes normally sent to secondary windows
    // (downloads, preferences, applog, scan-install-locations) open in root tab.
    store.dispatch(
      actions.evolveTab({
        tab: windState.navigation.tab,
        replace: replace ?? false,
        wind,
        url,
        resource,
      })
    );
  });

  watcher.on(actions.newTab, async (store, action) => {
    store.dispatch(
      actions.navigate({ wind: action.payload.wind, url: "itch://new-tab" })
    );
  });

  watcher.on(actions.focusNthTab, async (store, action) => {
    const { wind, index } = action.payload;
    const openTabs = store.getState().winds[wind]?.navigation.openTabs ?? [];
    const tab = openTabs[index - 1];
    if (tab) {
      store.dispatch(actions.tabFocused({ wind, tab }));
    }
  });

  watcher.on(actions.showPreviousTab, async (store, action) => {
    const { wind } = action.payload;
    const nav = store.getState().winds[wind]?.navigation;
    if (!nav || nav.openTabs.length === 0) return;
    const idx = nav.openTabs.indexOf(nav.tab);
    const nextIdx = (idx - 1 + nav.openTabs.length) % nav.openTabs.length;
    store.dispatch(actions.tabFocused({ wind, tab: nav.openTabs[nextIdx] }));
  });

  watcher.on(actions.showNextTab, async (store, action) => {
    const { wind } = action.payload;
    const nav = store.getState().winds[wind]?.navigation;
    if (!nav || nav.openTabs.length === 0) return;
    const idx = nav.openTabs.indexOf(nav.tab);
    const nextIdx = (idx + 1) % nav.openTabs.length;
    store.dispatch(actions.tabFocused({ wind, tab: nav.openTabs[nextIdx] }));
  });

  watcher.on(actions.closeTab, async (store, action) => {
    const { wind, tab } = action.payload;
    const nav = store.getState().winds[wind]?.navigation;
    if (!nav || !store.getState().preferences.enableTabs) return;
    if (nav.openTabs.length <= 1) {
      store.dispatch(actions.closeAllTabs({ wind }));
      return;
    }
    let andFocus: string | undefined;
    if (nav.tab === tab) {
      const idx = nav.openTabs.indexOf(tab);
      andFocus = nav.openTabs[idx + 1] ?? nav.openTabs[idx - 1];
    }
    store.dispatch(actions.tabsClosed({ wind, tabs: [tab], andFocus }));
    if (isAndroidNative()) {
      void embeddedBrowser.destroy(tab).catch(() => {});
    }
    if (andFocus) {
      store.dispatch(actions.tabFocused({ wind, tab: andFocus }));
    }
  });

  watcher.on(actions.closeAllTabs, async (store, action) => {
    const { wind } = action.payload;
    const rs = store.getState();
    const nav = rs.winds[wind]?.navigation;
    if (!nav || !rs.preferences.enableTabs) return;
    const tab = uuid();
    const tabsToDestroy = [...nav.openTabs];
    store.dispatch(actions.tabOpened({ wind, url: "itch://new-tab", tab }));
    store.dispatch(
      actions.tabsClosed({ wind, tabs: nav.openTabs, andFocus: tab })
    );
    if (isAndroidNative()) {
      for (const oldTab of tabsToDestroy) {
        void embeddedBrowser.destroy(oldTab).catch(() => {});
      }
    }
    store.dispatch(actions.tabFocused({ wind, tab }));
  });

  watcher.on(actions.openInExternalBrowser, async (store, action) => {
    const { url } = action.payload;
    if (isAndroidNative()) {
      try {
        await androidBridge.openExternalUrl(url);
      } catch (err: any) {
        store.dispatch(
          actions.statusMessage({
            message: err?.message || `Could not open external URL: ${url}`,
          })
        );
      }
      return;
    }
    if (/^https?:|^mailto:/i.test(url)) {
      window.open(url, "_blank", "noopener,noreferrer");
    }
  });

  watcher.on(actions.openAppLog, async (store) => {
    const err = new UnsupportedInBrowserError(
      "actions.openAppLog",
      "requires native Android file manager bridge"
    );
    store.dispatch(actions.statusMessage({ message: err.message }));
  });
}

export function registerAndroidNavigationMenuReactors(watcher: Watcher) {
  watcher.on(actions.tabGoBack, async (store, action) => {
    const { wind, tab } = action.payload;
    const ti = store.getState().winds[wind]?.tabInstances[tab];
    if (!ti) return;
    const nextIndex = computeBackIndex(ti.currentIndex, ti.history.length);
    if (nextIndex === null) return;
    store.dispatch(
      actions.tabGoToIndex({
        wind,
        tab,
        index: nextIndex,
      })
    );
  });

  watcher.on(actions.tabGoForward, async (store, action) => {
    const { wind, tab } = action.payload;
    const ti = store.getState().winds[wind]?.tabInstances[tab];
    if (!ti) return;
    const nextIndex = computeForwardIndex(ti.currentIndex, ti.history.length);
    if (nextIndex === null) return;
    store.dispatch(
      actions.tabGoToIndex({
        wind,
        tab,
        index: nextIndex,
      })
    );
  });

  watcher.on(actions.tabGoToIndex, async (store, action) => {
    const { wind, tab, index } = action.payload;
    const ti = store.getState().winds[wind]?.tabInstances[tab];
    if (!ti) return;
    const validIndex = computeTargetHistoryIndex(
      ti.currentIndex,
      ti.history.length,
      index
    );
    if (validIndex === null) return;
    store.dispatch(
      actions.tabWentToIndex({
        wind,
        tab,
        index: validIndex,
        oldIndex: ti.currentIndex,
      })
    );
  });

  watcher.on(actions.commandGoBack, async (store, action) => {
    const { wind } = action.payload;
    const tab = store.getState().winds[wind]?.navigation.tab;
    if (!tab) return;
    store.dispatch(actions.tabGoBack({ wind, tab }));
  });

  watcher.on(actions.commandGoForward, async (store, action) => {
    const { wind } = action.payload;
    const tab = store.getState().winds[wind]?.navigation.tab;
    if (!tab) return;
    store.dispatch(actions.tabGoForward({ wind, tab }));
  });

  watcher.on(actions.commandBack, async (store, action) => {
    const { wind } = action.payload;
    const tab = store.getState().winds[wind]?.navigation.tab;
    if (!tab) return;
    store.dispatch(actions.tabGoBack({ wind, tab }));
  });

  watcher.on(actions.commandReload, async (store, action) => {
    const { wind } = action.payload;
    const tab = store.getState().winds[wind]?.navigation.tab;
    if (!tab) return;
    store.dispatch(actions.tabReloaded({ wind, tab }));
  });

  watcher.on(actions.openUserMenu, async (store, action) => {
    const { wind, clientX, clientY } = action.payload;
    const username = store.getState().profile.profile?.user?.username;
    showContextMenu({
      title: username ? `Signed in as ${username}` : "Menu",
      template: buildAndroidUserMenuTemplate(wind || "root"),
      clientX,
      clientY,
    });
  });

  watcher.on(actions.popupContextMenu, async (_store, action) => {
    const { template, clientX, clientY } = action.payload;
    const filtered = filterAndroidContextTemplate(template ?? []);
    if (filtered.length === 0) {
      return;
    }
    showContextMenu({
      template: filtered,
      clientX,
      clientY,
    });
  });

  watcher.on(actions.openTabBackHistory, async (store, action) => {
    const { wind, tab, clientX, clientY } = action.payload;
    const ti = store.getState().winds[wind]?.tabInstances[tab];
    if (!ti) return;
    const template = buildHistoryMenuTemplate({
      history: ti.history,
      currentIndex: ti.currentIndex,
      direction: "back",
      wind,
      tab,
    });
    if (template.length === 0) return;
    showContextMenu({
      title: "Back history",
      template,
      clientX,
      clientY,
    });
  });

  watcher.on(actions.openTabForwardHistory, async (store, action) => {
    const { wind, tab, clientX, clientY } = action.payload;
    const ti = store.getState().winds[wind]?.tabInstances[tab];
    if (!ti) return;
    const template = buildHistoryMenuTemplate({
      history: ti.history,
      currentIndex: ti.currentIndex,
      direction: "forward",
      wind,
      tab,
    });
    if (template.length === 0) return;
    showContextMenu({
      title: "Forward history",
      template,
      clientX,
      clientY,
    });
  });

  watcher.on(actions.openGameContextMenu, async (store, action) => {
    const { wind, game, clientX, clientY } = action.payload;
    const caveIds = store.getState().commons.caveIdsByGameId[String(game.id)];
    const isInstalled = Array.isArray(caveIds) && caveIds.length > 0;
    showContextMenu({
      title: game.title,
      template: buildAndroidGameContextMenuTemplate({
        game,
        isInstalled,
        wind: wind || "root",
      }),
      clientX,
      clientY,
    });
  });
}

export function registerAndroidLocationReactors(
  watcher: Watcher,
  deps: SafLocationsDeps = defaultSafLocationsDeps
) {
  watcher.on(actions.addInstallLocation, async (store) => {
    const result = await addSafLocation(deps);
    if (result.status === "cancelled") {
      return;
    }
    if (result.status === "error") {
      store.dispatch(actions.statusMessage({ message: result.message }));
      return;
    }
    store.dispatch(
      actions.statusMessage({
        message: `Added export folder: ${result.directory.displayName}`,
      })
    );
    store.dispatch(actions.installLocationsChanged({}));
  });

  watcher.on(actions.removeInstallLocation, async (store, action) => {
    const { id } = action.payload;
    if (!isValidSafContentUri(id)) {
      store.dispatch(
        actions.statusMessage({
          message:
            "App-private Butler install storage is managed by Android and cannot be removed.",
        })
      );
      return;
    }
    const res = await removeSafLocation(id, deps);
    if (!res.ok) {
      store.dispatch(
        actions.statusMessage({
          message: res.message || "Could not remove folder permission.",
        })
      );
      return;
    }
    store.dispatch(
      actions.statusMessage({
        message: "Removed SAF export folder permission.",
      })
    );
    store.dispatch(actions.installLocationsChanged({}));
  });

  watcher.on(actions.browseInstallLocation, async (store, action) => {
    store.dispatch(
      actions.navigate({
        wind: "root",
        url: `itch://locations/${encodeURIComponent(action.payload.id)}`,
      })
    );
  });

  watcher.on(actions.silentlyScanInstallLocations, async () => {
    // App-private Butler install location is fixed; SAF folders are validated on demand.
  });
}

function registerUnsupportedNativeReactors(watcher: Watcher) {
  watcher.on(actions.retrySetup, async (store) => {
    if (isAndroidNative()) {
      try {
        const status = await androidBridge.butlerRestart();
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
          err?.message || "Failed to restart bundled Android Butler daemon.";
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
        store.dispatch(actions.statusMessage({ message }));
      }
      return;
    }
    const err = new ButlerUnavailableError("setup");
    store.dispatch(
      actions.setupStatus({
        icon: "error",
        message: err.message,
        rawError: {
          message: err.message,
          stack: err.stack,
        },
        log: "Standalone browser build running without Electron or Butler daemon.",
      })
    );
    store.dispatch(actions.statusMessage({ message: err.message }));
  });

  watcher.on(actions.checkForComponentUpdates, async (store) => {
    const err = new UnsupportedInBrowserError(
      "actions.checkForComponentUpdates",
      "Broth component updates are replaced by bundled native binaries on Android"
    );
    store.dispatch(actions.statusMessage({ message: err.message }));
  });

  watcher.on(actions.clearBrowsingDataRequest, async (store) => {
    const err = new UnsupportedInBrowserError(
      "actions.clearBrowsingDataRequest",
      "requires native WebView cache/cookie bridge"
    );
    store.dispatch(actions.statusMessage({ message: err.message }));
  });

  watcher.on(actions.openSteamShortcutsDialog, async (store) => {
    const err = new UnsupportedInBrowserError(
      "actions.openSteamShortcutsDialog",
      "Steam shortcut management is desktop-only"
    );
    store.dispatch(actions.statusMessage({ message: err.message }));
  });
}

export interface AuthReactorDeps {
  isNativeAndroid: () => boolean;
  butlerdCall: <T = any>(
    method: string,
    params?: Record<string, unknown>
  ) => Promise<T>;
  resetOAuthSession: () => Promise<unknown>;
  resetDownloads: (store: Store) => Promise<void>;
  refreshDownloads: (store: Store) => void;
  refreshCaves: (store: Store) => void;
}

const defaultAuthDeps: AuthReactorDeps = {
  isNativeAndroid: isAndroidNative,
  butlerdCall: (method, params) => androidBridge.butlerdCall(method, params),
  resetOAuthSession: () => androidBridge.resetOAuthSession(),
  resetDownloads: (store) => resetDownloadsOnLogout(store),
  refreshDownloads: (store) => {
    void refreshAndroidDownloads(store);
  },
  refreshCaves: (store) => {
    void refreshAndroidCaves(store);
  },
};

async function performSavedLogin(
  store: Store,
  deps: AuthReactorDeps,
  profileId: number,
  username?: string
): Promise<void> {
  if (!deps.isNativeAndroid()) {
    store.dispatch(
      actions.loginFailed({
        username,
        error: new ButlerUnavailableError("Profile.UseSavedLogin"),
      })
    );
    return;
  }

  // Fence out any stale in-flight requests belonging to a previous account.
  const epoch = advanceAuthEpoch();
  store.dispatch(actions.attemptLogin({}));

  try {
    const res = await deps.butlerdCall<{ profile?: Profile }>(
      "Profile.UseSavedLogin",
      { profileId }
    );
    if (!isEpochCurrent(epoch)) {
      return;
    }
    const profile = res?.profile;
    if (!profile) {
      throw new Error("Butler returned an empty profile.");
    }
    await deps.resetDownloads(store);
    if (!isEpochCurrent(epoch)) {
      return;
    }
    recordActiveProfileLogin(profile.id);
    store.dispatch(actions.loginSucceeded({ profile }));
  } catch (err: any) {
    if (!isEpochCurrent(epoch)) {
      return;
    }
    const message =
      err?.message || "Could not restore saved account session.";
    store.dispatch(
      actions.loginFailed({
        username,
        error: {
          message,
          stack: err?.stack,
        },
      })
    );
    store.dispatch(actions.statusMessage({ message }));
  }
}

export function registerAndroidAuthReactors(
  watcher: Watcher,
  deps: AuthReactorDeps = defaultAuthDeps
) {
  watcher.on(actions.changeUser, async (store) => {
    store.dispatch(actions.requestLogout({}));
  });

  watcher.on(actions.useSavedLogin, async (store, action) => {
    const { profile } = action.payload;
    await performSavedLogin(store, deps, profile.id, profile.user?.username);
  });

  watcher.on(actions.useSavedLoginById, async (store, action) => {
    await performSavedLogin(store, deps, action.payload.profileId);
  });

  watcher.on(actions.forgetProfile, async (_store, action) => {
    // RememberedProfiles invokes Profile.Forget directly; here we only drop
    // our non-secret lastActiveProfileId preference if it matched.
    recordProfileForgotten(action.payload.profile.id);
  });

  watcher.on(actions.loginSucceeded, async (store, action) => {
    const profile = action.payload.profile;
    if (profile && typeof profile.id === "number") {
      recordActiveProfileLogin(profile.id);
    }
    const epoch = getAuthEpoch();
    if (deps.isNativeAndroid() && isEpochCurrent(epoch)) {
      deps.refreshDownloads(store);
      deps.refreshCaves(store);
    }
  });

  watcher.on(actions.requestLogout, async (store) => {
    recordExplicitLogout();
    advanceAuthEpoch();
    await deps.resetDownloads(store);
    if (deps.isNativeAndroid()) {
      void embeddedBrowser.destroy().catch(() => {});
      try {
        await deps.resetOAuthSession();
      } catch {
        // Still proceed to clear in-memory profile state cleanly.
      }
    }
    store.dispatch(actions.loggedOut({}));
  });
}

function registerAuthReactors(watcher: Watcher) {
  registerAndroidAuthReactors(watcher);
}

export function registerWebReactors(watcher: Watcher) {
  const logger = watcher.logger;
  registerLocaleReactors(watcher, logger);
  registerModalReactors(watcher);
  registerNavigationReactors(watcher);
  registerAndroidNavigationMenuReactors(watcher);
  registerAndroidLocationReactors(watcher);
  registerAuthReactors(watcher);
  registerAndroidDialogAndLaunchReactors(watcher);
  registerAndroidDownloadReactors(watcher);
  registerUnsupportedNativeReactors(watcher);
  watcher.validate();
}
