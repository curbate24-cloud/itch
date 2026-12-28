import { actions } from "common/actions";
import { Logger } from "common/logger";
import { Watcher } from "common/util/watcher";
import assert from "node:assert/strict";
import test from "node:test";
import {
  APP_PRIVATE_DESTINATION_ID,
  applyDownloadSnapshotToAutoExportJob,
  cancelAutoSafExport,
  enqueueAutoSafExport,
  getAutoExportJobForGame,
  getPreferredInstallDestination,
  resetAutoSafExportStateForTests,
  retryAutoSafExport,
  runAutoSafExportForGame,
  sanitizeExportFolderName,
  setPreferredInstallDestination,
  type AutoSafExportDeps,
} from "./auto-saf-export";
import {
  inAppBrowser,
  type AndroidDownloadSnapshot,
} from "./bridge";
import { UnsupportedInBrowserError } from "./errors";
import { normalizeItchBrowserUrl } from "./in-app-browser";
import { sanitizeAndroidDownloadSnapshot } from "./native-bridge";
import {
  BUTLER_RPC_TIMEOUTS_MS,
  cancelAndroidDownloadsDrive,
  getButlerRpcTimeoutMs,
  registerAndroidDownloadReactors,
  resetDownloadReactorStateForTests,
  type DownloadReactorDeps,
} from "./reactors/downloads";
import type { SafKeyValueStorage } from "./saf-locations";
import { resetAuthEpochForTests } from "./session-lifecycle";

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
  const state: any = {
    setup: { done: true },
    profile: { profile: { id: 1 } },
    downloads: { paused: false, speeds: [], items: {} },
    commons: { caves: {}, caveIdsByGameId: {} },
    gameUpdates: { updates: {} },
  };
  const dispatched: any[] = [];
  const store: any = {
    getState: () => state,
    dispatch: (action: any) => {
      dispatched.push(action);
      if (action.type === "setDownloadsPaused") {
        state.downloads.paused = action.payload.paused;
      }
    },
  };
  return { store, state, dispatched };
}

function makeSnapshot(
  overrides: Partial<AndroidDownloadSnapshot> = {}
): AndroidDownloadSnapshot {
  return {
    downloadId: "dl-dir-1",
    displayName: "My Game",
    phase: "completed",
    bytesTransferred: 1024,
    totalBytes: 1024,
    progress: 1,
    bps: 512,
    sha256: null,
    destinationUri: "content://com.android.externalstorage.documents/tree/primary%3AGames/document/My%20Game",
    partialCleanedUp: null,
    errorCode: null,
    errorMessage: null,
    updatedAtMs: 1000,
    currentFile: null,
    filesCompleted: 3,
    totalFiles: 3,
    failedCount: 0,
    folderName: "My Game",
    treeUri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
    sourceSubdir: "my-game",
    ...overrides,
  };
}

test("normalizeItchBrowserUrl enforces itch.io allowlist and upgrades http to https", () => {
  assert.equal(normalizeItchBrowserUrl(""), "https://itch.io/");
  assert.equal(normalizeItchBrowserUrl("itch.io/games/free"), "https://itch.io/games/free");
  assert.equal(
    normalizeItchBrowserUrl("http://garula.itch.io/the-freak-circus"),
    "https://garula.itch.io/the-freak-circus"
  );
  assert.equal(
    normalizeItchBrowserUrl("https://img.itch.zone/aW1nLzEucG5n/original/x.png"),
    "https://img.itch.zone/aW1nLzEucG5n/original/x.png"
  );
  assert.equal(normalizeItchBrowserUrl("https://evil-example.com/"), null);
  assert.equal(normalizeItchBrowserUrl("https://itch.io.evil.com/"), null);
  assert.equal(normalizeItchBrowserUrl("javascript:alert(1)"), null);
  assert.equal(normalizeItchBrowserUrl("file:///etc/passwd"), null);
  assert.equal(normalizeItchBrowserUrl("content://com.example/secret"), null);
  assert.equal(normalizeItchBrowserUrl("itch://oauth-callback?code=abc"), null);
  assert.equal(normalizeItchBrowserUrl("https://user:pass@itch.io/"), null);
  assert.equal(normalizeItchBrowserUrl("https://itch.io/\r\nfoo"), null);
});

test("inAppBrowser.open fails explicitly outside Android native shell", async () => {
  await assert.rejects(
    () => inAppBrowser.open({ url: "https://itch.io/" }),
    (err: unknown) => err instanceof UnsupportedInBrowserError
  );
});

test("Downloads.Drive.Cancel uses short control timeout and is dispatched on cancel", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();

  assert.equal(
    getButlerRpcTimeoutMs("Downloads.Drive.Cancel"),
    BUTLER_RPC_TIMEOUTS_MS.downloadsDriveCancel
  );
  assert.ok(BUTLER_RPC_TIMEOUTS_MS.downloadsDriveCancel <= 10_000);

  let resolveDrive!: (v: any) => void;
  let markStarted!: () => void;
  const started = new Promise<void>((r) => {
    markStarted = r;
  });
  const calls: Array<{ method: string; timeoutMs?: number }> = [];
  const cancelledIds: string[] = [];

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method, _params, opts) => {
      calls.push({ method, timeoutMs: opts?.timeoutMs });
      if (method === "Downloads.Drive") {
        markStarted();
        return new Promise((resolve) => {
          resolveDrive = resolve;
        });
      }
      return {};
    },
    butlerCancel: async (requestId) => {
      cancelledIds.push(requestId);
      resolveDrive?.({});
      return { cancelled: true, requestId };
    },
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "drive-cancel-test-1",
  };

  const watcher = new Watcher(new Logger());
  registerAndroidDownloadReactors(watcher, deps);
  const { store, state } = createFakeStore();
  const handler = watcher.reactors[actions.setDownloadsPaused({ paused: false }).type][0];

  state.downloads.paused = false;
  const drivePromise = handler(store, actions.setDownloadsPaused({ paused: false }));
  await started;

  await cancelAndroidDownloadsDrive(deps);
  await drivePromise;

  const cancelRpc = calls.find((c) => c.method === "Downloads.Drive.Cancel");
  assert.ok(cancelRpc, "expected Downloads.Drive.Cancel RPC to be sent");
  assert.equal(cancelRpc!.timeoutMs, BUTLER_RPC_TIMEOUTS_MS.downloadsDriveCancel);
  assert.deepEqual(cancelledIds, ["drive-cancel-test-1"]);
});

test("pollDrive awaits in-flight Downloads.Drive.Cancel before starting a new driver", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();

  const events: string[] = [];
  let releaseFirstCancel!: () => void;
  let firstDriveStarted!: () => void;
  const firstStarted = new Promise<void>((r) => {
    firstDriveStarted = r;
  });
  let secondDriveStarted!: () => void;
  const secondStarted = new Promise<void>((r) => {
    secondDriveStarted = r;
  });
  let driveCount = 0;

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      if (method === "Downloads.Drive") {
        driveCount++;
        const id = driveCount;
        events.push(`drive-start-${id}`);
        if (id === 1) {
          firstDriveStarted();
          return new Promise(() => {});
        }
        secondDriveStarted();
        return {};
      }
      if (method === "Downloads.Drive.Cancel") {
        events.push("cancel-rpc-start");
        await new Promise<void>((resolve) => {
          releaseFirstCancel = resolve;
        });
        events.push("cancel-rpc-end");
        return {};
      }
      return {};
    },
    butlerCancel: async (requestId) => {
      events.push(`local-cancel-${requestId}`);
      return { cancelled: true, requestId };
    },
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => `req-${driveCount + 1}`,
  };

  const watcher = new Watcher(new Logger());
  registerAndroidDownloadReactors(watcher, deps);
  const { store, state } = createFakeStore();
  const handler = watcher.reactors[actions.setDownloadsPaused({ paused: false }).type][0];

  state.downloads.paused = false;
  void handler(store, actions.setDownloadsPaused({ paused: false }));
  await firstStarted;

  // Trigger cancel that blocks until releaseFirstCancel fires
  const cancelPromise = cancelAndroidDownloadsDrive(deps);
  // Immediately attempt restart while cancel is still in flight
  const restartPromise = handler(store, actions.setDownloadsPaused({ paused: false }));
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(driveCount, 1, "second Downloads.Drive must wait for in-flight cancel");

  releaseFirstCancel();
  await cancelPromise;
  await secondStarted;
  await restartPromise;

  assert.equal(driveCount, 2);
  assert.ok(events.indexOf("cancel-rpc-end") < events.indexOf("drive-start-2"));
});

test("sanitizeExportFolderName and preferred destination persistence work safely", () => {
  const storage = createMemoryStorage();
  assert.equal(sanitizeExportFolderName("The Freak Circus: Demo!", 42), "The Freak Circus Demo!");
  assert.equal(sanitizeExportFolderName("../..", 42), "game-42");
  assert.equal(sanitizeExportFolderName("   ", 7), "game-7");
  assert.equal(sanitizeExportFolderName("My/Game\\Name*?", 9), "My Game Name");

  assert.equal(getPreferredInstallDestination({ storage }), APP_PRIVATE_DESTINATION_ID);

  const safUri = "content://com.android.externalstorage.documents/tree/primary%3AGames";
  assert.equal(setPreferredInstallDestination(safUri, { storage }), safUri);
  assert.equal(getPreferredInstallDestination({ storage }), safUri);

  assert.throws(() =>
    setPreferredInstallDestination("/storage/emulated/0/Games", { storage })
  );

  assert.equal(
    setPreferredInstallDestination(APP_PRIVATE_DESTINATION_ID, { storage }),
    APP_PRIVATE_DESTINATION_ID
  );
  assert.equal(getPreferredInstallDestination({ storage }), APP_PRIVATE_DESTINATION_ID);
});

test("auto-export directory lifecycle preserves internal copy on failure and succeeds on retry", async () => {
  resetAuthEpochForTests();
  resetAutoSafExportStateForTests();
  const storage = createMemoryStorage();
  const safUri = "content://com.android.externalstorage.documents/tree/primary%3AGames";
  let exportAttempt = 0;

  const deps: AutoSafExportDeps = {
    isNativeAndroid: () => true,
    storage,
    getStorageInfo: async () => ({
      availableBytes: 100_000_000,
      totalBytes: 500_000_000,
      stagingPath: "/app/files/butler/downloads-staging",
      installsPath: "/app/files/butler/installs",
    }),
    fetchCave: async () => ({
      cave: {
        id: "cave-77",
        installInfo: {
          installFolder: "/app/files/butler/installs/cool-game",
        },
      } as any,
    }),
    exportDirectoryToSaf: async (opts) => {
      exportAttempt++;
      assert.equal(opts.sourceSubdir, "cool-game");
      assert.equal(opts.treeUri, safUri);
      assert.equal(opts.folderName, "Cool Game");
      if (exportAttempt === 1) {
        return makeSnapshot({
          downloadId: opts.downloadId,
          phase: "failed",
          filesCompleted: 1,
          totalFiles: 3,
          failedCount: 1,
          currentFile: "assets/data.bin",
          errorCode: "PERMISSION_DENIED",
          errorMessage: "Folder permission revoked. Verified internal copy kept.",
        });
      }
      return makeSnapshot({
        downloadId: opts.downloadId,
        phase: "completed",
        filesCompleted: 3,
        totalFiles: 3,
        failedCount: 0,
      });
    },
    cancelDownload: async (downloadId) => ({ cancelled: true, downloadId }),
    now: () => 1700000000000 + exportAttempt,
  };

  const enqueued = enqueueAutoSafExport(
    {
      gameId: 77,
      gameTitle: "Cool: Game",
      treeUri: safUri,
      destinationLabel: "Games",
    },
    deps
  );
  assert.equal(enqueued.status, "pending");
  assert.equal(enqueued.folderName, "Cool Game");

  // First attempt fails halfway; must NOT mark completed
  const failed = await runAutoSafExportForGame(77, { caveId: "cave-77" }, deps);
  assert.equal(failed?.status, "failed");
  assert.equal(failed?.filesCompleted, 1);
  assert.equal(failed?.totalFiles, 3);
  assert.equal(failed?.failedCount, 1);
  assert.equal(failed?.sourceSubdir, "cool-game");

  // Retry succeeds cleanly using preserved internal copy
  const completed = await retryAutoSafExport(77, undefined, deps);
  assert.equal(completed?.status, "completed");
  assert.equal(completed?.filesCompleted, 3);
  assert.equal(completed?.totalFiles, 3);
  assert.equal(completed?.errorMessage, null);

  // Live progress snapshot maps cleanly
  const updated = applyDownloadSnapshotToAutoExportJob(
    makeSnapshot({
      downloadId: completed!.downloadId!,
      phase: "exporting",
      filesCompleted: 2,
      totalFiles: 3,
      currentFile: "index.html",
    }),
    deps
  );
  assert.equal(updated?.status, "exporting");
  assert.equal(updated?.currentFile, "index.html");

  // Pending job can be cancelled before starting
  enqueueAutoSafExport(
    { gameId: 88, gameTitle: "Other Game", treeUri: safUri },
    deps
  );
  assert.equal(await cancelAutoSafExport(88, deps), true);
  assert.equal(getAutoExportJobForGame(88, deps)?.status, "cancelled");
});

test("sanitizeAndroidDownloadSnapshot allowlists new directory export progress fields", () => {
  const clean = sanitizeAndroidDownloadSnapshot({
    downloadId: "dir-1",
    displayName: "My Game",
    phase: "exporting",
    bytesTransferred: 500,
    totalBytes: 1000,
    progress: 0.5,
    bps: 250,
    currentFile: "assets/sprite.png",
    filesCompleted: 2,
    totalFiles: 5,
    failedCount: 0,
    folderName: "My Game",
    treeUri: "content://provider/tree/abc",
    sourceSubdir: "my-game",
    secretToken: "must-be-dropped",
  });
  assert.equal(clean.currentFile, "assets/sprite.png");
  assert.equal(clean.filesCompleted, 2);
  assert.equal(clean.totalFiles, 5);
  assert.equal(clean.folderName, "My Game");
  assert.equal(clean.sourceSubdir, "my-game");
  assert.equal("secretToken" in clean, false);
});
