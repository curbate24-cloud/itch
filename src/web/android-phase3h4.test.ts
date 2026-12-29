import assert from "node:assert/strict";
import test from "node:test";
import { actions } from "common/actions";
import { UploadType, type Cave, type Game, type Upload } from "common/butlerd/messages";
import { Watcher } from "common/util/watcher";
import {
  computeEmbeddedViewportBounds,
  isEmbeddedBrowserSuppressed,
  registerEmbeddedBrowserBackConsumer,
  resetEmbeddedBrowserCoordStateForTests,
  setEmbeddedBrowserOverlayState,
  subscribeEmbeddedBrowserOverlay,
  tryConsumeEmbeddedBrowserBack,
} from "./embedded-browser-state";
import { isHtmlUpload, resolveHtmlEntryPoint } from "./html-game";
import { buildAndroidGameContextMenuTemplate } from "./navigation-helpers";
import {
  launchAndroidCave,
  registerAndroidDialogAndLaunchReactors,
} from "./reactors/dialogs";
import {
  registerAndroidDownloadReactors,
  resetDownloadReactorStateForTests,
} from "./reactors/downloads";
import { buildAndroidPlanDestinations } from "./plan-install-helpers";
import { APP_PRIVATE_DESTINATION_ID } from "./auto-saf-export";

const sampleGame: Game = {
  id: 9001,
  url: "https://studio.itch.io/space-hop",
  title: "Space Hop",
  shortText: "Arcade platformer",
  type: "default",
  classification: "game",
  publishedAt: "2026-01-01T00:00:00Z",
  createdAt: "2026-01-01T00:00:00Z",
  minPrice: 0,
  canBeBought: false,
  inPressSystem: false,
  pAndroid: false,
  pLinux: false,
  pOsx: false,
  pWindows: false,
  hasDemo: false,
};

const htmlUpload: Upload = {
  id: 4001,
  storage: "hosted",
  filename: "space-hop-html.zip",
  displayName: "Space Hop Web",
  size: 2_500_000,
  channelName: "html5",
  demo: false,
  preorder: false,
  type: UploadType.HTML,
  createdAt: "2026-01-01T00:00:00Z",
  updatedAt: "2026-01-01T00:00:00Z",
  platforms: {},
} as Upload;

const windowsUpload: Upload = {
  id: 4002,
  storage: "hosted",
  filename: "space-hop-win.zip",
  displayName: "Space Hop Windows",
  size: 120_000_000,
  channelName: "windows",
  demo: false,
  preorder: false,
  type: UploadType.Default,
  createdAt: "2026-01-01T00:00:00Z",
  updatedAt: "2026-01-01T00:00:00Z",
  platforms: { windows: "amd64" },
} as Upload;

function createMockStore(initialState: any) {
  const dispatched: any[] = [];
  const store: any = {
    getState: () => initialState,
    dispatch: (action: any) => {
      dispatched.push(action);
      return action;
    },
  };
  return { store, dispatched };
}

test("embedded browser overlay coordination hides view on modal/drawer/menu and handles back priority", () => {
  resetEmbeddedBrowserCoordStateForTests();
  const events: boolean[] = [];
  const unsub = subscribeEmbeddedBrowserOverlay((hidden) => events.push(hidden));

  assert.equal(isEmbeddedBrowserSuppressed(), false);
  setEmbeddedBrowserOverlayState({ hasModal: true });
  assert.equal(isEmbeddedBrowserSuppressed(), true);
  setEmbeddedBrowserOverlayState({ drawerOpen: true });
  assert.equal(isEmbeddedBrowserSuppressed(), true);
  setEmbeddedBrowserOverlayState({ hasModal: false });
  assert.equal(isEmbeddedBrowserSuppressed(), true);
  setEmbeddedBrowserOverlayState({ drawerOpen: false });
  assert.equal(isEmbeddedBrowserSuppressed(), false);
  setEmbeddedBrowserOverlayState({ menuOpen: true });
  assert.equal(isEmbeddedBrowserSuppressed(), true);
  unsub();
  assert.deepEqual(events, [true, false, true]);

  assert.equal(tryConsumeEmbeddedBrowserBack(), false);
  const unreg = registerEmbeddedBrowserBackConsumer(() => true);
  assert.equal(tryConsumeEmbeddedBrowserBack(), true);
  unreg();
  assert.equal(tryConsumeEmbeddedBrowserBack(), false);

  assert.equal(computeEmbeddedViewportBounds(null, 2), null);
  assert.equal(
    computeEmbeddedViewportBounds({ left: 0, top: 0, width: 0, height: 100 }, 2),
    null
  );
  assert.deepEqual(
    computeEmbeddedViewportBounds({ left: 10, top: 44, width: 390, height: 700 }, 2.75),
    { x: 10, y: 44, width: 390, height: 700, scale: 2.75 }
  );
});

test("actions.queueGame launches installed cave instead of re-downloading", async () => {
  resetDownloadReactorStateForTests();
  const installedCave: Cave = {
    id: "cave-9001",
    gameId: sampleGame.id,
    game: sampleGame,
    upload: htmlUpload,
    stats: {
      id: "cave-9001",
      installedAt: "2026-01-01T00:00:00Z",
      secondsRun: 0,
    },
    installInfo: {
      installFolder: "/data/user/0/io.itch.unofficial.app/files/installs/space-hop",
      installedSize: 2_500_000,
    },
  };

  const watcher = new Watcher({ warn() {}, info() {}, error() {}, debug() {} } as any);
  const rpcCalls: string[] = [];
  registerAndroidDownloadReactors(watcher, {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      rpcCalls.push(method);
      if (method === "Fetch.Cave") {
        return { cave: installedCave };
      }
      throw new Error(`Unexpected RPC ${method}`);
    },
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-1",
  });

  const { store, dispatched } = createMockStore({
    setup: { done: true },
    profile: { profile: { id: 77 } },
    commons: { caveIdsByGameId: { "9001": ["cave-9001"] }, caves: {} },
    winds: { root: { modals: [] } },
    downloads: { items: {}, paused: false, speeds: [] },
  });

  const queueGameAction = actions.queueGame({ game: sampleGame, caveId: "cave-9001" });
  for (const handler of watcher.reactors[queueGameAction.type] ?? []) {
    await handler(store, queueGameAction);
  }

  assert.deepEqual(rpcCalls, ["Fetch.Cave"]);
  assert.equal(dispatched.length, 1);
  assert.equal(dispatched[0].type, "queueLaunch");
  assert.equal(dispatched[0].payload.cave.id, "cave-9001");
});

test("actions.queueGame opens desktop PlanInstall modal when game is not installed", async () => {
  resetDownloadReactorStateForTests();
  const watcher = new Watcher({ warn() {}, info() {}, error() {}, debug() {} } as any);
  registerAndroidDownloadReactors(watcher, {
    isNativeAndroid: () => true,
    butlerdCall: async () => {
      throw new Error("Should not call Install.Queue directly");
    },
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-2",
  });

  const { store, dispatched } = createMockStore({
    setup: { done: true },
    profile: { profile: { id: 77 } },
    commons: { caveIdsByGameId: {}, caves: {} },
    winds: { root: { modals: [] } },
    downloads: { items: {}, paused: false, speeds: [] },
  });

  const queueGameAction = actions.queueGame({ game: sampleGame });
  for (const handler of watcher.reactors[queueGameAction.type] ?? []) {
    await handler(store, queueGameAction);
  }
  assert.equal(dispatched.length, 1);
  assert.equal(dispatched[0].type, "queueGameInstall");

  const installAction = dispatched[0];
  for (const handler of watcher.reactors[installAction.type] ?? []) {
    await handler(store, installAction);
  }
  assert.equal(dispatched.length, 2);
  assert.equal(dispatched[1].type, "openModal");
  assert.equal(dispatched[1].payload.widget, "planInstall");
  assert.equal(dispatched[1].payload.widgetParams.game.id, sampleGame.id);
});

test("launchAndroidCave launches valid HTML5 cave and rejects Windows binary honestly", async () => {
  const launched: any[] = [];
  const baseDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async () => ({}),
    getStorageInfo: async () => ({
      availableBytes: 5_000_000_000,
      totalBytes: 10_000_000_000,
      stagingPath: "/data/files/staging",
      installsPath: "/data/files/installs",
    }),
    listInstalledFiles: async () => ({
      ok: true,
      files: [
        { relativePath: "readme.html", sizeBytes: 100 },
        { relativePath: "Game/Play.HTML", sizeBytes: 2048 },
      ],
      errorCode: null,
      errorMessage: null,
    }),
    launchHtmlGame: async (opts: any) => {
      launched.push(opts);
      return { launched: true, entryPath: opts.entryPath };
    },
  };

  const { store: htmlStore } = createMockStore({
    profile: { profile: { id: 77 } },
    winds: { root: { modals: [] } },
  });
  const htmlCave: Cave = {
    id: "cave-html",
    gameId: sampleGame.id,
    game: sampleGame,
    upload: htmlUpload,
    installInfo: {
      installFolder: "/data/files/installs/space-hop",
      installedSize: 2148,
    },
  };
  const okRes = await launchAndroidCave(htmlStore, htmlCave, baseDeps);
  assert.equal(okRes.launched, true);
  assert.equal(launched.length, 1);
  assert.equal(launched[0].relativeSubdir, "space-hop");
  assert.equal(launched[0].entryPath, "Game/Play.HTML");

  const { store: winStore, dispatched: winDispatched } = createMockStore({
    profile: { profile: { id: 77 } },
    winds: { root: { modals: [] } },
  });
  const winCave: Cave = {
    id: "cave-win",
    gameId: sampleGame.id,
    game: sampleGame,
    upload: windowsUpload,
    installInfo: {
      installFolder: "/data/files/installs/space-hop-win",
      installedSize: 120_000_000,
    },
  };
  const winRes = await launchAndroidCave(winStore, winCave, baseDeps);
  assert.equal(winRes.launched, false);
  assert.match(winRes.reason ?? "", /cannot run natively on Android/i);
  assert.equal(winDispatched[0].type, "openModal");
  assert.equal(winDispatched[0].payload.widget, "showError");
});

test("collection and manage reactors open real upstream modals via Butler RPCs", async () => {
  const watcher = new Watcher({ warn() {}, info() {}, error() {}, debug() {} } as any);
  const rpcCalls: string[] = [];
  registerAndroidDialogAndLaunchReactors(watcher, {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      rpcCalls.push(method);
      if (method === "Fetch.Game") {
        return { game: sampleGame };
      }
      if (method === "Fetch.Caves") {
        return { items: [] };
      }
      if (method === "Fetch.Cave") {
        return {
          cave: {
            id: "cave-1",
            gameId: sampleGame.id,
            game: sampleGame,
            upload: htmlUpload,
          },
        };
      }
      return {};
    },
    getStorageInfo: async () => ({
      availableBytes: 1,
      totalBytes: 2,
      stagingPath: "/s",
      installsPath: "/i",
    }),
    listInstalledFiles: async () => ({ ok: true, files: [], errorCode: null, errorMessage: null }),
    launchHtmlGame: async () => ({ launched: true }),
  });

  const { store, dispatched } = createMockStore({
    profile: { profile: { id: 77 } },
    winds: { root: { modals: [] } },
  });

  const collAction = actions.openGameCollectionsDialog({ gameId: sampleGame.id });
  for (const handler of watcher.reactors[collAction.type] ?? []) {
    await handler(store, collAction);
  }
  const manageAction = actions.manageGame({ game: sampleGame });
  for (const handler of watcher.reactors[manageAction.type] ?? []) {
    await handler(store, manageAction);
  }
  const manageCaveAction = actions.manageCave({ caveId: "cave-1", fromManageGame: true });
  for (const handler of watcher.reactors[manageCaveAction.type] ?? []) {
    await handler(store, manageCaveAction);
  }

  assert.deepEqual(rpcCalls, ["Fetch.Game", "Fetch.Caves", "Fetch.Cave"]);
  assert.deepEqual(
    dispatched.map((a) => a.payload.widget),
    ["gameCollections", "manageGame", "manageCave"]
  );
});

test("resolveHtmlEntryPoint deprioritizes doc HTML and preserves real casing; isHtmlUpload handles standalone .html only", () => {
  assert.equal(isHtmlUpload(htmlUpload), true);
  assert.equal(isHtmlUpload(windowsUpload), false);
  assert.equal(
    isHtmlUpload({ ...windowsUpload, filename: "game.html", platforms: {} }),
    true
  );
  assert.equal(
    isHtmlUpload({ ...windowsUpload, filename: "game.zip", platforms: {} }),
    false
  );

  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "README.html", sizeBytes: 10 },
      { relativePath: "build/GameRunner.HTML", sizeBytes: 200 },
    ]),
    "build/GameRunner.HTML"
  );
  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "nested/Index.htm", sizeBytes: 20 },
      { relativePath: "other/a/index.html", sizeBytes: 20 },
    ]),
    "nested/Index.htm"
  );
  assert.equal(
    resolveHtmlEntryPoint([{ relativePath: "../evil/index.html", sizeBytes: 10 }]),
    null
  );
});

test("PlanInstall destination builder includes app-private POSIX storage and SAF folders; context menu exposes Collections & Manage", () => {
  const destinations = buildAndroidPlanDestinations(
    {
      availableBytes: 2_000_000_000,
      totalBytes: 8_000_000_000,
      stagingPath: "/s",
      installsPath: "/i",
    },
    [
      {
        uri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
        displayName: "Games",
        accessible: true,
        isDefault: false,
      } as any,
    ]
  );

  assert.equal(destinations.length, 2);
  assert.equal(destinations[0].id, APP_PRIVATE_DESTINATION_ID);
  assert.equal(destinations[0].isSaf, false);
  assert.equal(destinations[1].isSaf, true);
  assert.equal(destinations[1].treeUri?.startsWith("content://"), true);

  const menu = buildAndroidGameContextMenuTemplate({
    game: sampleGame,
    isInstalled: true,
  });
  assert.ok(menu.some((i) => i.id === "android-game-collections"));
  assert.ok(menu.some((i) => i.id === "android-game-manage"));
});
