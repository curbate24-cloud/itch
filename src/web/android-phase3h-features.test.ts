import assert from "node:assert/strict";
import test, { afterEach } from "node:test";
import { actions } from "common/actions";
import { UploadType, type Upload } from "common/butlerd/messages";
import { Watcher } from "common/util/watcher";
import { htmlGame } from "./bridge";
import { UnsupportedInBrowserError } from "./errors";
import {
  classifyUploadForAndroid,
  groupUploadsForInstallDialog,
  isHtmlUpload,
  resolveHtmlEntryPoint,
} from "./html-game";
import {
  BUTLER_RPC_TIMEOUTS_MS,
  checkAndroidGameUpdates,
  getButlerRpcTimeoutMs,
  refreshAndroidCaves,
  refreshAndroidDownloads,
  registerAndroidDownloadReactors,
  resetDownloadReactorStateForTests,
  sanitizeUserErrorMessage,
  uninstallAndroidCave,
  type DownloadReactorDeps,
} from "./reactors/downloads";
import { resetAuthEpochForTests } from "./session-lifecycle";

function makeUpload(overrides: Partial<Upload>): Upload {
  return {
    id: 1,
    gameId: 10,
    filename: "game.zip",
    displayName: "Game",
    size: 1024,
    type: UploadType.Default,
    position: 0,
    preorder: false,
    demo: false,
    storage: "hosted" as any,
    channelName: "",
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
    platforms: {},
    ...overrides,
  } as Upload;
}

function makeFakeStore(initial?: Partial<any>) {
  const dispatched: any[] = [];
  const state = {
    setup: { done: true },
    profile: { profile: { id: 42, user: { id: 7, username: "tester" } } },
    downloads: {
      paused: true,
      items: {},
      speeds: [],
    },
    commons: { caves: {}, caveIdsByGameId: {} },
    gameUpdates: { updates: {}, checking: false },
    ...initial,
  };
  return {
    dispatched,
    getState: () => state,
    dispatch: (action: any) => {
      dispatched.push(action);
      return action;
    },
  } as any;
}

afterEach(() => {
  resetDownloadReactorStateForTests();
  resetAuthEpochForTests();
});

test("Butler RPC timeout policy uses long timeout for Downloads.Drive and CheckUpdate", () => {
  assert.equal(
    getButlerRpcTimeoutMs("Downloads.Drive"),
    BUTLER_RPC_TIMEOUTS_MS.downloadsDrive
  );
  assert.ok(getButlerRpcTimeoutMs("Downloads.Drive") >= 3_600_000);
  assert.equal(
    getButlerRpcTimeoutMs("CheckUpdate"),
    BUTLER_RPC_TIMEOUTS_MS.checkUpdate
  );
  assert.equal(
    getButlerRpcTimeoutMs("Install.PlanUpload"),
    BUTLER_RPC_TIMEOUTS_MS.installPlan
  );
  assert.equal(
    getButlerRpcTimeoutMs("Uninstall.Perform"),
    BUTLER_RPC_TIMEOUTS_MS.installPlan
  );
  assert.equal(
    getButlerRpcTimeoutMs("Downloads.List"),
    BUTLER_RPC_TIMEOUTS_MS.defaultCall
  );
});

test("sanitizeUserErrorMessage strips raw stderrTail and formats timeout clearly", () => {
  const raw =
    'Butler RPC "Downloads.Drive" timed out after 30000ms (pid=1234, exitCode=null, stderrTail=[{"msg":"internal"}]).';
  const cleaned = sanitizeUserErrorMessage(new Error(raw), "Fallback");
  assert.ok(!cleaned.includes("stderrTail"));
  assert.ok(!cleaned.includes("pid=1234"));
  assert.match(cleaned, /timed out/i);
  assert.match(cleaned, /retry/i);
  assert.equal(sanitizeUserErrorMessage({}, "Fallback"), "Fallback");
});

test("concurrent refreshAndroidDownloads and refreshAndroidCaves deduplicate in-flight RPCs", async () => {
  const store = makeFakeStore();
  let listCalls = 0;
  let cavesCalls = 0;
  let releaseList!: () => void;
  let releaseCaves!: () => void;
  const listGate = new Promise<void>((r) => {
    releaseList = r;
  });
  const cavesGate = new Promise<void>((r) => {
    releaseCaves = r;
  });

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method) => {
      if (method === "Downloads.List") {
        listCalls++;
        await listGate;
        return { downloads: [] };
      }
      if (method === "Fetch.Caves") {
        cavesCalls++;
        await cavesGate;
        return { items: [] };
      }
      return {};
    },
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-1",
  };

  const p1 = refreshAndroidDownloads(store, deps);
  const p2 = refreshAndroidDownloads(store, deps);
  const c1 = refreshAndroidCaves(store, deps);
  const c2 = refreshAndroidCaves(store, deps);

  releaseList();
  releaseCaves();
  await Promise.all([p1, p2, c1, c2]);

  assert.equal(listCalls, 1);
  assert.equal(cavesCalls, 1);
});

test("concurrent checkAndroidGameUpdates deduplicates and passes long timeout", async () => {
  const store = makeFakeStore();
  let calls = 0;
  let seenTimeout: number | undefined;
  let release!: () => void;
  const gate = new Promise<void>((r) => {
    release = r;
  });

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method, _params, opts) => {
      if (method === "CheckUpdate") {
        calls++;
        seenTimeout = opts?.timeoutMs;
        await gate;
        return { updates: [] };
      }
      return {};
    },
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-2",
  };

  const a = checkAndroidGameUpdates(store, deps);
  const b = checkAndroidGameUpdates(store, deps);
  release();
  await Promise.all([a, b]);

  assert.equal(calls, 1);
  assert.equal(seenTimeout, BUTLER_RPC_TIMEOUTS_MS.checkUpdate);
});

test("uninstallAndroidCave calls Uninstall.Perform and refreshes caves", async () => {
  const store = makeFakeStore();
  const calls: Array<{ method: string; params: any }> = [];
  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method, params) => {
      calls.push({ method, params });
      if (method === "Fetch.Caves") return { items: [] };
      return {};
    },
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-3",
  };

  const outcome = await uninstallAndroidCave(store, "cave-99", true, deps);
  assert.equal(outcome.ok, true);
  assert.equal(calls[0].method, "Uninstall.Perform");
  assert.deepEqual(calls[0].params, { caveId: "cave-99", hard: true });
  assert.equal(calls[1].method, "Fetch.Caves");
  assert.ok(store.dispatched.some((a: any) => a.type === "uninstallEnded"));
});

test("showDownloadError reactor sanitizes raw stderr before displaying status message", async () => {
  const store = makeFakeStore({
    downloads: {
      paused: true,
      speeds: [],
      items: {
        "dl-1": {
          id: "dl-1",
          game: { id: 1, title: "Demo Game" },
          error: "timeout",
          errorMessage:
            'Butler RPC "Downloads.Drive" timed out after 30000ms (pid=55, exitCode=null, stderrTail=[secret])',
        },
      },
    },
  });
  const watcher = new Watcher(console as any);
  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async () => ({}),
    butlerCancel: async (requestId) => ({ cancelled: true, requestId }),
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "req-err",
  };
  registerAndroidDownloadReactors(watcher, deps);
  await watcher.reactors["showDownloadError"][0](
    store,
    actions.showDownloadError({ id: "dl-1" })
  );
  const status = store.dispatched.find((a: any) => a.type === "statusMessage");
  assert.ok(status);
  assert.ok(!status.payload.message.includes("stderrTail"));
  assert.ok(status.payload.message.includes("Demo Game"));
});

test("isHtmlUpload strictly checks UploadType.HTML and never treats plain zip as HTML", () => {
  const htmlUp = makeUpload({ id: 1, filename: "game.zip", type: UploadType.HTML });
  const winZip = makeUpload({
    id: 2,
    filename: "game-win.zip",
    type: UploadType.Default,
    platforms: { windows: "amd64" },
  });
  const plainZip = makeUpload({
    id: 3,
    filename: "mystery.zip",
    type: UploadType.Default,
  });

  assert.equal(isHtmlUpload(htmlUp), true);
  assert.equal(isHtmlUpload(winZip), false);
  assert.equal(isHtmlUpload(plainZip), false);
  assert.equal(isHtmlUpload(null), false);
});

test("groupUploadsForInstallDialog puts HTML5 first, desktop/other in OTHER DOWNLOADS, and deduplicates", () => {
  const htmlUp = makeUpload({
    id: 1,
    filename: "web.zip",
    type: UploadType.HTML,
  });
  const winUp = makeUpload({
    id: 2,
    filename: "pc.zip",
    type: UploadType.Default,
    platforms: { windows: "amd64" },
  });
  const apkUp = makeUpload({
    id: 3,
    filename: "app.apk",
    type: UploadType.Default,
  });
  const linUp = makeUpload({
    id: 4,
    filename: "linux.tar.gz",
    type: UploadType.Default,
    platforms: { linux: "amd64" },
  });

  const grouped = groupUploadsForInstallDialog([winUp, htmlUp, apkUp], [htmlUp, linUp]);
  assert.deepEqual(
    grouped.primary.map((u) => u.id),
    [1]
  );
  assert.deepEqual(
    grouped.other.map((u) => u.id),
    [2, 3, 4]
  );
  assert.equal(classifyUploadForAndroid(htmlUp).compatibleWithAndroidPlayer, true);
  assert.equal(classifyUploadForAndroid(winUp).compatibleWithAndroidPlayer, false);
  assert.equal(classifyUploadForAndroid(apkUp).category, "apk");
});

test("resolveHtmlEntryPoint selects safe entry HTML and rejects traversal paths", () => {
  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "assets/data.js", sizeBytes: 10 },
      { relativePath: "sub/index.html", sizeBytes: 20 },
      { relativePath: "index.html", sizeBytes: 30 },
    ]),
    "index.html"
  );

  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "deep/nested/index.html", sizeBytes: 10 },
      { relativePath: "build/index.html", sizeBytes: 20 },
    ]),
    "build/index.html"
  );

  assert.equal(
    resolveHtmlEntryPoint([{ relativePath: "play.htm", sizeBytes: 15 }]),
    "play.htm"
  );

  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "../escape/index.html", sizeBytes: 10 },
      { relativePath: "foo\\index.html", sizeBytes: 10 },
    ]),
    null
  );

  assert.equal(
    resolveHtmlEntryPoint([
      { relativePath: "a.html", sizeBytes: 10 },
      { relativePath: "b.html", sizeBytes: 10 },
    ]),
    null
  );
});

test("htmlGame.launch rejects explicitly with UnsupportedInBrowserError outside Android", async () => {
  await assert.rejects(
    () =>
      htmlGame.launch({
        gameId: 1,
        title: "Test",
        relativeSubdir: "game-1",
        entryPath: "index.html",
      }),
    (err: unknown) => err instanceof UnsupportedInBrowserError
  );
});
