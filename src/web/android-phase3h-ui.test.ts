import assert from "node:assert/strict";
import test from "node:test";
import { actions } from "common/actions";
import type { Game } from "common/butlerd/messages";
import { Logger } from "common/logger";
import { Watcher } from "common/util/watcher";
import {
  buildAndroidGameContextMenuTemplate,
  buildAndroidUserMenuTemplate,
  buildHistoryMenuTemplate,
  closeContextMenu,
  computeBackIndex,
  computeForwardIndex,
  computeTargetHistoryIndex,
  filterAndroidContextTemplate,
  getActiveContextMenu,
  resetContextMenuForTests,
  resolveAndroidTopbarTitle,
  resolveMenuItemLabel,
  subscribeContextMenu,
} from "./navigation-helpers";
import {
  registerAndroidLocationReactors,
  registerAndroidNavigationMenuReactors,
} from "./reactors/index";
import {
  addSafLocation,
  getDefaultSafLocation,
  getStoredDefaultSafUri,
  isValidSafContentUri,
  listSafLocations,
  removeSafLocation,
  setDefaultSafLocation,
  type SafKeyValueStorage,
  type SafLocationsDeps,
} from "./saf-locations";
import { resolveBackAction } from "./session-lifecycle";

function createMemoryStorage(): SafKeyValueStorage {
  const map = new Map<string, string>();
  return {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => {
      map.set(k, v);
    },
    removeItem: (k) => {
      map.delete(k);
    },
  };
}

function createFakeStore() {
  const dispatched: any[] = [];
  const state: any = {
    setup: { done: true },
    profile: { profile: { id: 10, user: { id: 10, username: "alice" } } },
    commons: {
      caves: {},
      caveIdsByGameId: { "42": ["cave-42"] },
    },
    winds: {
      root: {
        navigation: { tab: "tab-1", openTabs: ["tab-1"] },
        modals: [],
        tabInstances: {
          "tab-1": {
            currentIndex: 1,
            history: [
              { url: "itch://featured" },
              { url: "itch://library/owned" },
              { url: "itch://games/42" },
            ],
          },
        },
      },
    },
  };

  const store = {
    getState: () => state,
    dispatch: (action: any) => {
      dispatched.push(action);
      return action;
    },
  } as any;

  return { store, state, dispatched };
}

function makeFakeSafDeps(
  overrides?: Partial<SafLocationsDeps>
): { deps: SafLocationsDeps; calls: string[]; storage: SafKeyValueStorage } {
  const calls: string[] = [];
  const storage = overrides?.storage ?? createMemoryStorage();
  const deps: SafLocationsDeps = {
    isNativeAndroid: () => true,
    selectDirectory: async () => {
      calls.push("selectDirectory");
      return {
        status: "selected",
        directory: {
          uri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
          displayName: "Games",
          authority: "com.android.externalstorage.documents",
          hasPersistedRead: true,
          hasPersistedWrite: true,
          persistedAtMs: 1000,
          exists: true,
          isDirectory: true,
          canRead: true,
          canWrite: true,
          accessible: true,
          status: "valid",
          errorCode: null,
          errorMessage: null,
        },
        code: null,
        message: null,
      };
    },
    getSelectedDirectories: async () => {
      calls.push("getSelectedDirectories");
      return [
        {
          uri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
          displayName: "Games",
          authority: "com.android.externalstorage.documents",
          hasPersistedRead: true,
          hasPersistedWrite: true,
          persistedAtMs: 1000,
          exists: true,
          isDirectory: true,
          canRead: true,
          canWrite: true,
          accessible: true,
          status: "valid",
          errorCode: null,
          errorMessage: null,
        },
      ];
    },
    validateDirectory: async (uri: string) => {
      calls.push(`validateDirectory:${uri}`);
      return {
        valid: true,
        status: "valid",
        uri,
        displayName: "Games",
        authority: "com.android.externalstorage.documents",
        hasPersistedRead: true,
        hasPersistedWrite: true,
        persistedAtMs: 1000,
        exists: true,
        isDirectory: true,
        canRead: true,
        canWrite: true,
        errorCode: null,
        errorMessage: null,
      };
    },
    releaseDirectoryPermission: async (uri: string) => {
      calls.push(`releaseDirectoryPermission:${uri}`);
      return {
        released: true,
        uri,
        hadPermission: true,
        errorCode: null,
        errorMessage: null,
      };
    },
    storage,
    ...overrides,
  };
  return { deps, calls, storage };
}

function makeTestGame(id = 42): Game {
  return {
    id,
    title: "Celeste Classic",
    url: `https://example.itch.io/celeste-${id}`,
    shortText: "Climb the mountain",
    type: "default",
  } as unknown as Game;
}

async function runWatcherAction(watcher: Watcher, store: any, action: any) {
  const handlers = watcher.reactors[action.type] ?? [];
  for (const handler of handlers) {
    await handler(store, action);
  }
}

test("history index helpers enforce strict bounds", () => {
  assert.equal(computeBackIndex(0, 3), null);
  assert.equal(computeBackIndex(1, 3), 0);
  assert.equal(computeBackIndex(2, 3), 1);

  assert.equal(computeForwardIndex(2, 3), null);
  assert.equal(computeForwardIndex(1, 3), 2);
  assert.equal(computeForwardIndex(0, 3), 1);

  assert.equal(computeTargetHistoryIndex(1, 3, -1), null);
  assert.equal(computeTargetHistoryIndex(1, 3, 3), null);
  assert.equal(computeTargetHistoryIndex(1, 3, 1), null);
  assert.equal(computeTargetHistoryIndex(1, 3, 0), 0);
  assert.equal(computeTargetHistoryIndex(0, 0, 0), null);
});

test("resolveBackAction enforces modal -> menu -> drawer -> go_back -> exit priority", () => {
  assert.equal(
    resolveBackAction({
      hasModal: true,
      menuOpen: true,
      drawerOpen: true,
      canGoBack: true,
    }),
    "close_modal"
  );
  assert.equal(
    resolveBackAction({
      hasModal: false,
      menuOpen: true,
      drawerOpen: true,
      canGoBack: true,
    }),
    "close_menu"
  );
  assert.equal(
    resolveBackAction({
      hasModal: false,
      menuOpen: false,
      drawerOpen: true,
      canGoBack: true,
    }),
    "close_drawer"
  );
  assert.equal(
    resolveBackAction({
      hasModal: false,
      menuOpen: false,
      drawerOpen: false,
      canGoBack: true,
    }),
    "go_back"
  );
  assert.equal(
    resolveBackAction({
      hasModal: false,
      menuOpen: false,
      drawerOpen: false,
      canGoBack: false,
    }),
    "exit"
  );
});

test("navigation reactors translate back/forward/command actions into tabWentToIndex", async () => {
  resetContextMenuForTests();
  const { store, state, dispatched } = createFakeStore();
  const watcher = new Watcher(new Logger({ sinks: { console: false } }));
  registerAndroidNavigationMenuReactors(watcher);

  await runWatcherAction(
    watcher,
    store,
    actions.tabGoBack({ wind: "root", tab: "tab-1" })
  );
  await runWatcherAction(
    watcher,
    store,
    actions.tabGoToIndex({ wind: "root", tab: "tab-1", index: 0 })
  );
  assert.equal(dispatched[0].type, "tabGoToIndex");
  assert.equal(dispatched[0].payload.index, 0);
  assert.equal(dispatched[1].type, "tabWentToIndex");
  assert.equal(dispatched[1].payload.oldIndex, 1);
  assert.equal(dispatched[1].payload.index, 0);

  dispatched.length = 0;
  await runWatcherAction(
    watcher,
    store,
    actions.commandGoForward({ wind: "root" })
  );
  assert.equal(dispatched[0].type, "tabGoForward");

  dispatched.length = 0;
  await runWatcherAction(
    watcher,
    store,
    actions.commandReload({ wind: "root" })
  );
  assert.equal(dispatched[0].type, "tabReloaded");

  // At index 0, tabGoBack must not emit tabGoToIndex.
  dispatched.length = 0;
  state.winds.root.tabInstances["tab-1"].currentIndex = 0;
  await runWatcherAction(
    watcher,
    store,
    actions.tabGoBack({ wind: "root", tab: "tab-1" })
  );
  assert.equal(dispatched.length, 0);
});

test("menu reactors open Android overlay menus, strip DevTools, and support subscribe/close", async () => {
  resetContextMenuForTests();
  const { store } = createFakeStore();
  const watcher = new Watcher(new Logger({ sinks: { console: false } }));
  registerAndroidNavigationMenuReactors(watcher);

  const seen: Array<number | null> = [];
  const unsubscribe = subscribeContextMenu((menu) => {
    seen.push(menu ? menu.template.length : null);
  });

  await runWatcherAction(
    watcher,
    store,
    actions.openUserMenu({ wind: "root", clientX: 10, clientY: 20 })
  );
  const userMenu = getActiveContextMenu();
  assert.ok(userMenu);
  assert.equal(userMenu.title, "Signed in as alice");
  assert.ok(
    userMenu.template.some(
      (i) => i.action?.type === "navigate" && i.action.payload.url === "itch://locations"
    )
  );
  assert.ok(
    userMenu.template.some((i) => i.action?.type === "changeUser")
  );

  await runWatcherAction(
    watcher,
    store,
    actions.popupContextMenu({
      wind: "root",
      clientX: 0,
      clientY: 0,
      template: [
        {
          localizedLabel: ["browser.popout"],
          action: actions.openInExternalBrowser({ url: "https://itch.io" }),
        },
        { type: "separator" },
        {
          localizedLabel: ["browser.open_devtools"],
          action: actions.openDevTools({ wind: "root", tab: "tab-1" }),
        },
      ],
    })
  );
  const filtered = getActiveContextMenu();
  assert.ok(filtered);
  assert.equal(filtered.template.length, 1);
  assert.equal(resolveMenuItemLabel(filtered.template[0]), "Open in browser");

  closeContextMenu();
  assert.equal(getActiveContextMenu(), null);
  assert.ok(seen.includes(null));
  unsubscribe();
});

test("game context menu separates Library management view from external Store URL", async () => {
  resetContextMenuForTests();
  const { store } = createFakeStore();
  const watcher = new Watcher(new Logger({ sinks: { console: false } }));
  registerAndroidNavigationMenuReactors(watcher);

  const game = makeTestGame(42);
  await runWatcherAction(
    watcher,
    store,
    actions.openGameContextMenu({
      wind: "root",
      game,
      clientX: 5,
      clientY: 5,
    })
  );
  const menu = getActiveContextMenu();
  assert.ok(menu);
  assert.equal(menu.title, "Celeste Classic");
  const detailsItem = menu.template.find((i) => i.id === "android-game-details");
  const storeItem = menu.template.find((i) => i.id === "android-game-store");
  assert.equal(detailsItem?.label, "Manage Installed Game");
  assert.equal(detailsItem?.action?.payload.url, "itch://games/42");
  assert.equal(storeItem?.action?.type, "openInExternalBrowser");
  assert.equal(storeItem?.action?.payload.url, game.url);

  // Also ensure un-installed games label details cleanly.
  const uninstalledTemplate = buildAndroidGameContextMenuTemplate({
    game: makeTestGame(99),
    isInstalled: false,
  });
  assert.equal(uninstalledTemplate[0].label, "View Game Details");
  assert.equal(buildAndroidUserMenuTemplate("root").length >= 8, true);
});

test("history menu builder and topbar title resolver produce honest labels", () => {
  const history = [
    { url: "itch://featured" },
    { url: "itch://library/owned" },
    { url: "itch://games/42" },
  ] as any;
  const back = buildHistoryMenuTemplate({
    history,
    currentIndex: 2,
    direction: "back",
    wind: "root",
    tab: "tab-1",
  });
  assert.equal(back.length, 2);
  assert.equal(back[0].label, "itch://library/owned");
  assert.equal(back[0].action?.payload.index, 1);

  const fwd = buildHistoryMenuTemplate({
    history,
    currentIndex: 0,
    direction: "forward",
    wind: "root",
    tab: "tab-1",
  });
  assert.equal(fwd.length, 2);
  assert.equal(fwd[0].label, "itch://library/owned");

  assert.equal(resolveAndroidTopbarTitle("itch://locations"), "Install Locations");
  assert.equal(resolveAndroidTopbarTitle("itch://downloads"), "Downloads");
  assert.equal(resolveAndroidTopbarTitle("itch://games/42", "My Game"), "My Game");
  assert.equal(resolveAndroidTopbarTitle("https://itch.io/games"), "itch.io");
  assert.equal(
    filterAndroidContextTemplate([
      { type: "separator" },
      { label: "A" },
      { type: "separator" },
      { type: "separator" },
      { label: "B" },
      { type: "separator" },
    ]).length,
    3
  );
});

test("SAF install locations reject raw POSIX paths and handle cancellation cleanly", async () => {
  assert.equal(isValidSafContentUri("/data/user/0/io.itch/files"), false);
  assert.equal(isValidSafContentUri("file:///sdcard/Games"), false);
  assert.equal(
    isValidSafContentUri(
      "content://com.android.externalstorage.documents/tree/primary%3AGames"
    ),
    true
  );

  // Cancellation produces no error and does not mutate default storage.
  const cancelled = makeFakeSafDeps({
    selectDirectory: async () => ({
      status: "cancelled",
      directory: null,
      code: null,
      message: null,
    }),
  });
  const cancelRes = await addSafLocation(cancelled.deps);
  assert.equal(cancelRes.status, "cancelled");
  assert.equal(getStoredDefaultSafUri(cancelled.deps), null);

  // POSIX path returned from a buggy bridge is strictly rejected.
  const posix = makeFakeSafDeps({
    selectDirectory: async () => ({
      status: "selected",
      directory: {
        uri: "/storage/emulated/0/Download",
        displayName: "Download",
        authority: "",
        hasPersistedRead: true,
        hasPersistedWrite: true,
        persistedAtMs: 1,
        exists: true,
        isDirectory: true,
        canRead: true,
        canWrite: true,
        accessible: true,
        status: "invalid_uri",
        errorCode: null,
        errorMessage: null,
      },
      code: null,
      message: null,
    }),
  });
  const posixRes = await addSafLocation(posix.deps);
  assert.equal(posixRes.status, "error");
  assert.equal(posixRes.code, "INVALID_URI");
  assert.equal(getStoredDefaultSafUri(posix.deps), null);
});

test("SAF install locations support add, default persistence, revoked detection, and safe removal", async () => {
  const uri =
    "content://com.android.externalstorage.documents/tree/primary%3AGames";
  const { deps, calls } = makeFakeSafDeps();

  const added = await addSafLocation(deps);
  assert.equal(added.status, "selected");
  assert.equal(added.directory.isDefault, true);
  assert.equal(getStoredDefaultSafUri(deps), uri);

  const listed = await listSafLocations(deps);
  assert.equal(listed.length, 1);
  assert.equal(listed[0].isDefault, true);
  assert.equal(listed[0].valid, true);

  const defaultEntry = await getDefaultSafLocation(deps);
  assert.equal(defaultEntry?.uri, uri);

  // Simulate revoked permission — default lookup must return null and setDefault must fail.
  const revokedDeps = makeFakeSafDeps({
    storage: deps.storage,
    validateDirectory: async () => ({
      valid: false,
      status: "permission_revoked",
      uri,
      displayName: "Games",
      authority: "com.android.externalstorage.documents",
      hasPersistedRead: false,
      hasPersistedWrite: false,
      persistedAtMs: null,
      exists: false,
      isDirectory: false,
      canRead: false,
      canWrite: false,
      errorCode: "PERMISSION_REVOKED",
      errorMessage: "Access was revoked by Android.",
    }),
  });
  const revokedList = await listSafLocations(revokedDeps.deps);
  assert.equal(revokedList[0].valid, false);
  assert.equal(revokedList[0].validationMessage, "Access was revoked by Android.");
  assert.equal(await getDefaultSafLocation(revokedDeps.deps), null);
  const setRevoked = await setDefaultSafLocation(uri, revokedDeps.deps);
  assert.equal(setRevoked.ok, false);

  // Removal releases permission and clears default URI.
  const removed = await removeSafLocation(uri, deps);
  assert.equal(removed.ok, true);
  assert.equal(removed.released, true);
  assert.equal(getStoredDefaultSafUri(deps), null);
  assert.ok(calls.includes(`releaseDirectoryPermission:${uri}`));

  // Non-Android runtime fails honestly without pretending to pick a folder.
  const webDeps = makeFakeSafDeps({ isNativeAndroid: () => false });
  const webAdd = await addSafLocation(webDeps.deps);
  assert.equal(webAdd.status, "error");
  assert.deepEqual(await listSafLocations(webDeps.deps), []);
});

test("location reactors protect app-private Butler storage and invoke SAF picker on addInstallLocation", async () => {
  const { store, dispatched } = createFakeStore();
  const { deps, calls } = makeFakeSafDeps();
  const watcher = new Watcher(new Logger({ sinks: { console: false } }));
  registerAndroidLocationReactors(watcher, deps);

  await runWatcherAction(
    watcher,
    store,
    actions.addInstallLocation({ wind: "root" })
  );
  assert.ok(calls.includes("selectDirectory"));
  assert.ok(
    dispatched.some((a) => a.type === "installLocationsChanged")
  );

  // Removing app-private Butler default must be refused without calling SAF release.
  dispatched.length = 0;
  await runWatcherAction(
    watcher,
    store,
    actions.removeInstallLocation({ id: "android-default" })
  );
  assert.ok(
    dispatched.some(
      (a) =>
        a.type === "statusMessage" &&
        /cannot be removed/i.test(a.payload.message)
    )
  );
  assert.ok(!calls.some((c) => c.startsWith("releaseDirectoryPermission:")));

  // Removing a real content:// URI releases permission and dispatches installLocationsChanged.
  dispatched.length = 0;
  const uri =
    "content://com.android.externalstorage.documents/tree/primary%3AGames";
  await runWatcherAction(
    watcher,
    store,
    actions.removeInstallLocation({ id: uri })
  );
  assert.ok(calls.includes(`releaseDirectoryPermission:${uri}`));
  assert.ok(
    dispatched.some((a) => a.type === "installLocationsChanged")
  );
});
