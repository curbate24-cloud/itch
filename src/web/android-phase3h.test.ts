import assert from "node:assert/strict";
import test from "node:test";
import { actions } from "common/actions";
import { Logger } from "common/logger";
import { Watcher } from "common/util/watcher";
import { downloads } from "./bridge";
import { NativeBridgeError, UnsupportedInBrowserError } from "./errors";
import {
  createDownloadsBridge,
  sanitizeAndroidDownloadSnapshot,
} from "./native-bridge";
import {
  registerAndroidDownloadReactors,
  resetDownloadReactorStateForTests,
  resetDownloadsOnLogout,
  type DownloadReactorDeps,
} from "./reactors/downloads";
import {
  advanceAuthEpoch,
  createForegroundResumer,
  getAuthEpoch,
  isEpochCurrent,
  isSessionExpiredError,
  resetAuthEpochForTests,
  resolveBackAction,
} from "./session-lifecycle";

function createFakeStore(initial?: {
  setupDone?: boolean;
  hasProfile?: boolean;
  paused?: boolean;
}) {
  const dispatched: any[] = [];
  const state = {
    setup: { done: initial?.setupDone ?? true },
    profile: {
      profile: initial?.hasProfile === false ? null : { id: 1, user: { id: 1, username: "dev" } },
    },
    downloads: {
      paused: initial?.paused ?? true,
      speeds: [0, 0, 0],
      items: {},
      progresses: {},
    },
  };
  const store = {
    getState: () => state,
    dispatch: (action: any) => {
      dispatched.push(action);
      if (action.type === actions.setDownloadsPaused({ paused: true }).type) {
        state.downloads.paused = action.payload.paused;
      }
      return action;
    },
  } as any;
  return { store, state, dispatched };
}

test("sanitizeAndroidDownloadSnapshot allowlists fields and drops unexpected secrets", () => {
  const clean = sanitizeAndroidDownloadSnapshot({
    downloadId: "dl-1",
    displayName: "game.zip",
    phase: "completed",
    bytesTransferred: 1024,
    totalBytes: 1024,
    progress: 1.5, // clamped to 1
    bps: 512,
    sha256: "a".repeat(64),
    destinationUri: "content://tree/doc",
    partialCleanedUp: null,
    errorCode: null,
    errorMessage: null,
    updatedAtMs: 12345,
    code: "SECRET_CODE",
    codeVerifier: "SECRET_VERIFIER",
    cookie: "SECRET_COOKIE",
  });

  assert.equal(clean.downloadId, "dl-1");
  assert.equal(clean.phase, "completed");
  assert.equal(clean.progress, 1);
  assert.equal("code" in clean, false);
  assert.equal("codeVerifier" in clean, false);
  assert.equal("cookie" in clean, false);

  const fallback = sanitizeAndroidDownloadSnapshot({ phase: "unknown-phase" });
  assert.equal(fallback.phase, "failed");
});

test("createDownloadsBridge forwards calls and rejects missing plugin methods", async () => {
  const calls: Array<{ name: string; payload: unknown }> = [];
  const bridge = createDownloadsBridge({
    downloadExportToSaf: async (payload) => {
      calls.push({ name: "export", payload });
      return sanitizeAndroidDownloadSnapshot({
        downloadId: payload.downloadId,
        displayName: payload.destinationName,
        phase: "completed",
        bytesTransferred: 10,
        totalBytes: 10,
        progress: 1,
        bps: 10,
        sha256: "b".repeat(64),
        destinationUri: "content://tree/game.zip",
        updatedAtMs: 1,
      });
    },
    downloadCancel: async (payload) => {
      calls.push({ name: "cancel", payload });
      return { cancelled: true, downloadId: payload.downloadId };
    },
    downloadList: async () => ({
      downloads: [
        sanitizeAndroidDownloadSnapshot({
          downloadId: "dl-2",
          displayName: "x.zip",
          phase: "exporting",
        }),
      ],
    }),
    downloadClearFinished: async () => ({ removedCount: 2 }),
    downloadStorageInfo: async () => ({
      availableBytes: 5000,
      totalBytes: 10000,
      stagingPath: "/private/staging",
    }),
  });

  const exported = await bridge.exportToSaf({
    downloadId: "dl-1",
    stagedRelativePath: "g/file.zip",
    treeUri: "content://tree",
    destinationName: "file.zip",
    deleteStagedOnSuccess: true,
  });
  assert.equal(exported.phase, "completed");
  assert.equal(calls[0].name, "export");

  const cancelled = await bridge.cancel("dl-1");
  assert.equal(cancelled.cancelled, true);

  const listed = await bridge.list();
  assert.equal(listed.length, 1);

  const cleared = await bridge.clearFinished();
  assert.equal(cleared.removedCount, 2);

  const info = await bridge.storageInfo();
  assert.equal(info.availableBytes, 5000);

  const emptyBridge = createDownloadsBridge({});
  await assert.rejects(
    () => emptyBridge.list(),
    (err: unknown) => err instanceof NativeBridgeError && err.code === "NOT_IMPLEMENTED"
  );
});

test("downloads namespace throws UnsupportedInBrowserError outside Android", async () => {
  await assert.rejects(
    () => downloads.list(),
    (err: unknown) => err instanceof UnsupportedInBrowserError
  );
  await assert.rejects(
    () => downloads.cancel("dl-1"),
    (err: unknown) => err instanceof UnsupportedInBrowserError
  );
  await assert.rejects(
    () => downloads.storageInfo(),
    (err: unknown) => err instanceof UnsupportedInBrowserError
  );
});

test("authEpoch fences late post-logout results and isSessionExpiredError detects expiry", () => {
  resetAuthEpochForTests();
  const epochBefore = getAuthEpoch();
  assert.equal(isEpochCurrent(epochBefore), true);
  const epochAfter = advanceAuthEpoch();
  assert.equal(isEpochCurrent(epochBefore), false);
  assert.equal(isEpochCurrent(epochAfter), true);

  assert.equal(isSessionExpiredError({ code: "OAUTH_SESSION_EXPIRED" }), true);
  assert.equal(isSessionExpiredError({ rpcCode: 401 }), true);
  assert.equal(isSessionExpiredError({ message: "Invalid API key" }), true);
  assert.equal(isSessionExpiredError({ message: "HTTP 401 unauthorized" }), true);
  assert.equal(isSessionExpiredError({ message: "Network timeout" }), false);
});

test("resolveBackAction enforces modal > drawer > tab history > exit priority", () => {
  assert.equal(
    resolveBackAction({ hasModal: true, drawerOpen: true, canGoBack: true }),
    "close_modal"
  );
  assert.equal(
    resolveBackAction({ hasModal: false, drawerOpen: true, canGoBack: true }),
    "close_drawer"
  );
  assert.equal(
    resolveBackAction({ hasModal: false, drawerOpen: false, canGoBack: true }),
    "go_back"
  );
  assert.equal(
    resolveBackAction({ hasModal: false, drawerOpen: false, canGoBack: false }),
    "exit"
  );
});

test("createForegroundResumer checks health, restarts if unhealthy, and refreshes downloads", async () => {
  let restarts = 0;
  let refreshes = 0;
  let healthy = true;
  const resumer = createForegroundResumer({
    healthCheck: async () => ({ ok: healthy }),
    restartButler: async () => {
      restarts += 1;
    },
    isAuthenticated: () => true,
    refreshDownloads: () => {
      refreshes += 1;
    },
  });

  assert.equal(await resumer(), "healthy");
  assert.equal(restarts, 0);
  assert.equal(refreshes, 1);

  healthy = false;
  assert.equal(await resumer(), "restarted");
  assert.equal(restarts, 1);
  assert.equal(refreshes, 2);

  // Unauthenticated resume checks health without refreshing downloads.
  let unauthRefreshes = 0;
  let releaseHealth!: (v: { ok: boolean }) => void;
  let failedErr: unknown = null;
  const unauthResumer = createForegroundResumer({
    healthCheck: () =>
      new Promise((resolve) => {
        releaseHealth = resolve;
      }),
    restartButler: async () => {
      throw new Error("restart boom");
    },
    isAuthenticated: () => false,
    refreshDownloads: () => {
      unauthRefreshes += 1;
    },
    onError: (err) => {
      failedErr = err;
    },
  });
  const firstPending = unauthResumer();
  assert.equal(await unauthResumer(), "skipped");
  releaseHealth({ ok: true });
  assert.equal(await firstPending, "healthy");
  assert.equal(unauthRefreshes, 0);

  // Failed restart surfaces error cleanly without throwing.
  const failingResumer = createForegroundResumer({
    healthCheck: async () => ({ ok: false }),
    restartButler: async () => {
      throw new Error("butler offline");
    },
    isAuthenticated: () => true,
    refreshDownloads: () => {
      unauthRefreshes += 1;
    },
    onError: (err) => {
      failedErr = err;
    },
  });
  assert.equal(await failingResumer(), "failed");
  assert.equal(failedErr instanceof Error ? failedErr.message : "", "butler offline");
});

test("Android download reactor handles operations, active drive logout cancel, and ignores stale post-logout RPCs", async () => {
  resetAuthEpochForTests();
  resetDownloadReactorStateForTests();

  let resolveDelayedList: ((value: any) => void) | null = null;
  let resolveDrive: ((value: any) => void) | null = null;
  let markDriveStarted!: () => void;
  const driveStarted = new Promise<void>((resolve) => {
    markDriveStarted = resolve;
  });
  const rpcCalls: Array<{ method: string; params?: Record<string, unknown> }> = [];
  const cancelledIds: string[] = [];

  const deps: DownloadReactorDeps = {
    isNativeAndroid: () => true,
    butlerdCall: async (method, params) => {
      rpcCalls.push({ method, params });
      if (method === "Downloads.List" && resolveDelayedList) {
        return new Promise((resolve) => {
          resolveDelayedList!(resolve);
        });
      }
      if (method === "Downloads.Drive") {
        markDriveStarted();
        return new Promise((resolve) => {
          resolveDrive = resolve;
        });
      }
      return { downloads: [] };
    },
    butlerCancel: async (requestId) => {
      cancelledIds.push(requestId);
      if (resolveDrive) {
        resolveDrive({});
        resolveDrive = null;
      }
      return { cancelled: true, requestId };
    },
    addNotificationListener: async () => ({ remove: async () => {} }),
    createRequestId: () => "drive-req-1",
  };

  const watcher = new Watcher(new Logger());
  registerAndroidDownloadReactors(watcher, deps);
  const { store, state, dispatched } = createFakeStore({ setupDone: true, hasProfile: true });

  const dispatchAction = async (action: any) => {
    const handlers = watcher.reactors[action.type] ?? [];
    for (const h of handlers) {
      await h(store, action);
    }
  };

  await dispatchAction(actions.prioritizeDownload({ id: "dl-9" }));
  await dispatchAction(actions.discardDownload({ id: "dl-9" }));
  await dispatchAction(actions.retryDownload({ id: "dl-9" }));
  await dispatchAction(actions.clearFinishedDownloads({}));

  const methods = rpcCalls.map((c) => c.method);
  assert.ok(methods.includes("Downloads.Prioritize"));
  assert.ok(methods.includes("Downloads.Discard"));
  assert.ok(methods.includes("Downloads.Retry"));
  assert.ok(methods.includes("Downloads.ClearFinished"));
  assert.ok(methods.includes("Downloads.List"));

  // Start an active Downloads.Drive call, then verify logout cancels it.
  state.downloads.paused = false;
  const activeDrive = dispatchAction(actions.setDownloadsPaused({ paused: false }));
  await driveStarted;

  // Late response after logout must be discarded by authEpoch fencing.
  let lateResolve!: (value: any) => void;
  resolveDelayedList = (res) => {
    lateResolve = res;
  };
  const beforeCount = dispatched.length;
  const pendingRefresh = dispatchAction(actions.refreshDownloads({}));
  advanceAuthEpoch();
  await resetDownloadsOnLogout(store, deps);
  await activeDrive;
  lateResolve({ downloads: [{ id: "stale-download" }] });
  await pendingRefresh;

  const listedAfterLogout = dispatched
    .slice(beforeCount)
    .filter((a) => a.type === actions.downloadsListed({ downloads: [] }).type);
  assert.equal(listedAfterLogout.length, 1);
  assert.deepEqual(listedAfterLogout[0].payload.downloads, []);
  assert.deepEqual(cancelledIds, ["drive-req-1"]);
});
