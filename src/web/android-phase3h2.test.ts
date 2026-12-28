import assert from "node:assert/strict";
import test from "node:test";
import { actions } from "common/actions";
import { Logger } from "common/logger";
import { Watcher } from "common/util/watcher";
import { downloads } from "./bridge";
import { UnsupportedInBrowserError } from "./errors";
import {
  createDownloadsBridge,
  type ButlerNotificationEvent,
} from "./native-bridge";
import {
  ANDROID_DEFAULT_INSTALL_LOCATION_ID,
  checkAndroidGameUpdates,
  ensureAndroidInstallLocation,
  queueAndroidGameInstall,
  registerAndroidDownloadReactors,
  resetDownloadReactorStateForTests,
  resetDownloadsOnLogout,
  type DownloadReactorDeps,
} from "./reactors/downloads";
import { resetAuthEpochForTests } from "./session-lifecycle";

function createFakeStore() {
  const dispatched: any[] = [];
  const state: any = {
    setup: { done: true },
    profile: { profile: { id: 77, user: { id: 77, username: "tester" } } },
    downloads: {
      paused: true,
      speeds: [0, 0, 0],
      items: {},
      progresses: {},
    },
    commons: {
      caves: {},
      caveIdsByGameId: {},
      downloadKeys: {},
      downloadKeyIdsByGameId: {},
      locationSizes: {},
    },
    gameUpdates: {
      updates: {},
      checking: false,
      progress: -1,
    },
  };
  const store = {
    getState: () => state,
    dispatch: (action: any) => {
      dispatched.push(action);
      if (action.type === actions.setDownloadsPaused({ paused: true }).type) {
        state.downloads.paused = action.payload.paused;
      } else if (action.type === actions.commonsUpdated({}).type) {
        state.commons = { ...state.commons, ...action.payload };
      } else if (
        action.type ===
        actions.gameUpdateCheckStatus({ checking: false, progress: -1 }).type
      ) {
        state.gameUpdates = { ...state.gameUpdates, ...action.payload };
      } else if (
        action.type === actions.gameUpdateAvailable({ update: {} as any }).type
      ) {
        const u = action.payload.update;
        state.gameUpdates.updates[u.caveId] = u;
      }
      return action;
    },
  } as any;
  return { store, state, dispatched };
}

const sampleGame: any = {
  id: 101,
  url: "https://dev.itch.io/sample",
  title: "Sample Game",
  type: "default",
  classification: "game",
};

const sampleUpload: any = {
  id: 202,
  filename: "sample-android.zip",
  displayName: "Android Build",
  size: 4096,
  storage: "hosted",
  channelName: "android",
  type: "default",
  preorder: false,
  demo: false,
  platforms: {},
};

test("ensureAndroidInstallLocation registers POSIX path and rejects content:// URIs", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();
  const { store } = createFakeStore();
  const calls: Array<{ method: string; params: any }> = [];

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    getStorageInfo: async () => ({
      availableBytes: 50_000_000,
      totalBytes: 200_000_000,
      stagingPath: "/data/user/0/io.itch.unofficial.app/files/butler/downloads-staging",
      installsPath: "/data/user/0/io.itch.unofficial.app/files/butler/installs",
    }),
    butlerdCall: async (method, params) => {
      calls.push({ method, params });
      if (method === "Install.Locations.List") return { installLocations: [] };
      if (method === "Install.Locations.Add") {
        return {
          installLocation: {
            id: params?.id,
            path: params?.path,
            sizeInfo: { installedSize: 0 },
          },
        };
      }
      return {};
    },
    butlerCancel: async () => ({ cancelled: true, requestId: "r" }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-1",
  };

  const loc = await ensureAndroidInstallLocation(store, deps);
  assert.equal(loc.locationId, ANDROID_DEFAULT_INSTALL_LOCATION_ID);
  assert.deepEqual(
    calls.map((c) => c.method),
    ["Install.Locations.List", "Install.Locations.Add"]
  );
  assert.equal(
    calls[1].params.path,
    "/data/user/0/io.itch.unofficial.app/files/butler/installs"
  );

  resetDownloadReactorStateForTests();
  const safDeps: DownloadReactorDeps = {
    ...deps,
    getStorageInfo: async () => ({
      availableBytes: 50_000_000,
      totalBytes: 200_000_000,
      stagingPath: "/data/user/0/io.itch.unofficial.app/files/butler/downloads-staging",
      installsPath: "content://com.android.externalstorage.documents/tree/primary%3AGames",
    }),
  };
  await assert.rejects(
    () => ensureAndroidInstallLocation(store, safDeps),
    /content:\/\//
  );
});

test("queueAndroidGameInstall queries uploads, queues with ignoreInstallers:true, and unpauses queue", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();
  const { store, dispatched } = createFakeStore();
  const calls: Array<{ method: string; params: any }> = [];

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    getStorageInfo: async () => ({
      availableBytes: 50_000_000,
      totalBytes: 200_000_000,
      stagingPath: "/app/files/butler/downloads-staging",
      installsPath: "/app/files/butler/installs",
    }),
    butlerdCall: async (method, params) => {
      calls.push({ method, params });
      if (method === "Install.Locations.List") {
        return {
          installLocations: [
            { id: ANDROID_DEFAULT_INSTALL_LOCATION_ID, path: "/app/files/butler/installs" },
          ],
        };
      }
      if (method === "Install.GetUploads") {
        return { game: sampleGame, uploads: [sampleUpload] };
      }
      if (method === "Install.Queue") {
        return {
          id: "dl-101",
          reason: "install",
          caveId: "cave-101",
          game: sampleGame,
          upload: sampleUpload,
          installFolder: "/app/files/butler/installs/sample-game",
          stagingFolder: "/app/files/butler/downloads-staging",
          installLocationId: ANDROID_DEFAULT_INSTALL_LOCATION_ID,
        };
      }
      if (method === "Downloads.List") {
        return { downloads: [] };
      }
      return {};
    },
    butlerCancel: async () => ({ cancelled: true, requestId: "r" }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "drive-1",
  };

  const outcome = await queueAndroidGameInstall(
    store,
    { game: sampleGame, uploadId: sampleUpload.id },
    deps
  );
  assert.equal(outcome.ok, true);
  assert.equal(outcome.result?.id, "dl-101");

  const queueCall = calls.find((c) => c.method === "Install.Queue");
  assert.ok(queueCall, "Expected Install.Queue call");
  assert.equal(queueCall.params.ignoreInstallers, true);
  assert.equal(queueCall.params.queueDownload, true);
  assert.equal(queueCall.params.stagingFolder, "/app/files/butler/downloads-staging");
  assert.equal(queueCall.params.installLocationId, ANDROID_DEFAULT_INSTALL_LOCATION_ID);
  assert.ok(
    dispatched.some(
      (a) =>
        a.type === actions.setDownloadsPaused({ paused: false }).type &&
        a.payload.paused === false
    )
  );
});

test("Downloads.Drive.Finished triggers Fetch.Caves so installed status updates only after finish", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();
  const { store, state } = createFakeStore();
  let notify: ((e: ButlerNotificationEvent) => void) | null = null;
  let cavesFetchCount = 0;

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      if (method === "Downloads.Drive") {
        assert.equal(cavesFetchCount, 0);
        notify?.({
          method: "Downloads.Drive.Finished",
          params: { download: { id: "dl-101", game: sampleGame } },
        });
        await new Promise((r) => setTimeout(r, 15));
        return {};
      }
      if (method === "Fetch.Caves") {
        cavesFetchCount++;
        return {
          items: [
            {
              id: "cave-101",
              game: sampleGame,
              gameId: sampleGame.id,
              upload: sampleUpload,
              stats: { installedAt: "2026-12-28T00:00:00Z", secondsRun: 0 },
              installInfo: {
                installedSize: 4096,
                installLocation: ANDROID_DEFAULT_INSTALL_LOCATION_ID,
                installFolder: "/app/files/butler/installs/sample-game",
              },
            },
          ],
        };
      }
      if (method === "Downloads.List") return { downloads: [] };
      return {};
    },
    butlerCancel: async () => ({ cancelled: true, requestId: "r" }),
    addNotificationListener: async (listener) => {
      notify = listener;
      return { remove: async () => {} };
    },
    createRequestId: () => "drive-finish",
  };

  const watcher = new Watcher(new Logger());
  registerAndroidDownloadReactors(watcher, deps);
  const handler = watcher.reactors[actions.setDownloadsPaused({ paused: false }).type][0];
  state.downloads.paused = false;
  await handler(store, actions.setDownloadsPaused({ paused: false }));

  assert.equal(cavesFetchCount, 1);
  assert.ok(state.commons.caves["cave-101"]);
  assert.equal(state.commons.caves["cave-101"].gameId, 101);
  assert.equal(state.commons.caves["cave-101"].installedSize, 4096);
  assert.deepEqual(state.commons.caveIdsByGameId["101"], ["cave-101"]);
});

test("CheckUpdate dispatches gameUpdateAvailable and logout clears caves and update status", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();
  const { store, state } = createFakeStore();
  let notify: ((e: ButlerNotificationEvent) => void) | null = null;
  const sampleUpdate: any = {
    caveId: "cave-101",
    game: sampleGame,
    direct: true,
    choices: [{ upload: sampleUpload, confidence: 1, version: "2.0" }],
  };

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      if (method === "CheckUpdate") {
        notify?.({
          method: "GameUpdateAvailable",
          params: { update: sampleUpdate },
        });
        return { updates: [sampleUpdate], warnings: [] };
      }
      return {};
    },
    butlerCancel: async () => ({ cancelled: true, requestId: "r" }),
    addNotificationListener: async (listener) => {
      notify = listener;
      return { remove: async () => {} };
    },
    createRequestId: () => "req-upd",
  };

  await checkAndroidGameUpdates(store, deps);
  assert.ok(state.gameUpdates.updates["cave-101"]);
  assert.equal(state.gameUpdates.checking, false);

  state.commons.caves = { "cave-101": { id: "cave-101" } };
  state.commons.caveIdsByGameId = { "101": ["cave-101"] };
  await resetDownloadsOnLogout(store, deps);
  assert.deepEqual(state.commons.caves, {});
  assert.deepEqual(state.commons.caveIdsByGameId, {});
});

test("downloads bridge forwards sourceKind, sanitizes listInstalledFiles, and rejects in browser", async () => {
  let capturedExport: any = null;
  const bridge = createDownloadsBridge({
    downloadExportToSaf: async (opts) => {
      capturedExport = opts;
      return {
        downloadId: opts.downloadId,
        displayName: opts.destinationName,
        phase: "completed",
        bytesTransferred: 100,
        totalBytes: 100,
        progress: 1,
        bps: 100,
        sha256: "a".repeat(64),
        destinationUri: "content://tree/doc",
        partialCleanedUp: null,
        errorCode: null,
        errorMessage: null,
        updatedAtMs: 123,
      };
    },
    downloadListInstalledFiles: async () => ({
      ok: true,
      files: [
        { relativePath: "game-1/data.bin", sizeBytes: 512, secret: "dropped" } as any,
        { relativePath: "", sizeBytes: 10 },
      ],
      errorCode: null,
      errorMessage: null,
    }),
  });

  await bridge.exportToSaf({
    downloadId: "e1",
    stagedRelativePath: "game-1/data.bin",
    treeUri: "content://tree/games",
    destinationName: "data.bin",
    sourceKind: "installs",
  });
  assert.equal(capturedExport.sourceKind, "installs");

  const listed = await bridge.listInstalledFiles("game-1");
  assert.equal(listed.ok, true);
  assert.deepEqual(listed.files, [
    { relativePath: "game-1/data.bin", sizeBytes: 512 },
  ]);

  await assert.rejects(
    () => downloads.listInstalledFiles("game-1"),
    UnsupportedInBrowserError
  );
});
