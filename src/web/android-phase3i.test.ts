import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { actions } from "common/actions";
import { UploadType, type Cave, type Profile } from "common/butlerd/messages";
import { Logger } from "common/logger";
import { Watcher } from "common/util/watcher";
import type { AutoSafExportJob } from "./auto-saf-export";
import {
  deriveManageCopiesSummary,
  formatExportedCopyStateLabel,
  removeExportedCopyOnly,
} from "./manage-cave-model";
import {
  PROFILE_SESSION_STORAGE_KEY,
  pickAutoRestoreProfile,
  readProfileSessionPrefs,
  recordActiveProfileLogin,
  recordExplicitLogout,
  recordProfileForgotten,
  sortProfilesByRecent,
  type KeyValueStorageLike,
} from "./profile-session";
import { launchAndroidCave } from "./reactors/dialogs";
import { registerAndroidAuthReactors } from "./reactors/index";
import { resetAuthEpochForTests } from "./session-lifecycle";

function createMemoryStorage(): KeyValueStorageLike & { dump(): string } {
  const map = new Map<string, string>();
  return {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => {
      map.set(k, v);
    },
    removeItem: (k) => {
      map.delete(k);
    },
    dump: () => JSON.stringify(Object.fromEntries(map.entries())),
  };
}

function makeProfile(id: number, username: string, lastConnected: string): Profile {
  return {
    id,
    lastConnected,
    user: {
      id: id * 100,
      username,
      displayName: username.toUpperCase(),
      url: `https://${username}.itch.io`,
      coverUrl: "",
      developer: false,
      pressUser: false,
    },
  } as unknown as Profile;
}

function makeHtmlCave(gameId = 42, title = "Sample HTML5"): Cave {
  return {
    id: `cave-${gameId}`,
    gameId,
    game: {
      id: gameId,
      title,
      url: `https://example.itch.io/game-${gameId}`,
      type: "html",
    },
    upload: {
      id: 900,
      filename: "web-build.zip",
      type: UploadType.HTML,
      platforms: {},
    },
    installInfo: {
      installFolder: `/data/user/0/io.itch.unofficial.app/files/butler/installs/game-${gameId}`,
      installedSize: 2048,
    },
    stats: {
      installedAt: "2026-01-01T00:00:00Z",
    },
  } as unknown as Cave;
}

function makeExportJob(overrides?: Partial<AutoSafExportJob>): AutoSafExportJob {
  return {
    gameId: 42,
    gameTitle: "Sample HTML5",
    folderName: "Sample-HTML5-42",
    treeUri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
    destinationLabel: "Games",
    caveId: "cave-42",
    sourceSubdir: "game-42",
    downloadId: "dl-1",
    duplicatePolicy: "skip",
    status: "completed",
    filesCompleted: 3,
    totalFiles: 3,
    failedCount: 0,
    currentFile: null,
    bytesTransferred: 2048,
    totalBytes: 2048,
    errorCode: null,
    errorMessage: null,
    updatedAtMs: 1000,
    ...overrides,
  };
}

function createFakeStore() {
  const dispatched: any[] = [];
  const state: any = {
    setup: { done: true },
    profile: { profile: makeProfile(1, "alice", "2026-05-01T10:00:00Z") },
    commons: { caves: {}, caveIdsByGameId: {} },
    winds: { root: { modals: [], navigation: { tab: "t1", openTabs: ["t1"] }, tabInstances: {} } },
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

async function runAction(watcher: Watcher, store: any, action: any) {
  const handlers = watcher.reactors[action.type] ?? [];
  for (const h of handlers) {
    await h(store, action);
  }
}

test("profile session prefs persist only non-secret fields and honor explicit logout", () => {
  const storage = createMemoryStorage();

  // Default state
  assert.deepEqual(readProfileSessionPrefs(storage), {
    lastActiveProfileId: null,
    explicitlyLoggedOut: false,
  });

  // Record login stores only numeric profile ID + false logout flag
  recordActiveProfileLogin(7, storage);
  const raw = storage.dump();
  assert.ok(raw.includes(PROFILE_SESSION_STORAGE_KEY));
  assert.ok(!/token|password|cookie|secret|apiKey|verifier/i.test(raw));
  assert.deepEqual(readProfileSessionPrefs(storage), {
    lastActiveProfileId: 7,
    explicitlyLoggedOut: false,
  });

  // Explicit logout preserves lastActiveProfileId for ordering while blocking auto-restore
  recordExplicitLogout(storage);
  assert.deepEqual(readProfileSessionPrefs(storage), {
    lastActiveProfileId: 7,
    explicitlyLoggedOut: true,
  });

  const p1 = makeProfile(5, "alice", "2026-06-01T00:00:00Z");
  const p2 = makeProfile(7, "bob", "2026-05-01T00:00:00Z");

  assert.equal(
    pickAutoRestoreProfile([p1, p2], readProfileSessionPrefs(storage)),
    null
  );

  // When not explicitly logged out, restores lastActiveProfileId over newer unrelated profile
  recordActiveProfileLogin(7, storage);
  assert.equal(
    pickAutoRestoreProfile([p1, p2], readProfileSessionPrefs(storage))?.id,
    7
  );

  // Forgetting a non-active profile keeps lastActiveProfileId intact
  recordProfileForgotten(5, storage);
  assert.equal(readProfileSessionPrefs(storage).lastActiveProfileId, 7);

  // Forgetting the active profile clears lastActiveProfileId so next start picks most recent remaining
  recordProfileForgotten(7, storage);
  assert.equal(readProfileSessionPrefs(storage).lastActiveProfileId, null);
  assert.equal(
    pickAutoRestoreProfile([p1, p2], readProfileSessionPrefs(storage))?.id,
    5
  );
  assert.equal(sortProfilesByRecent([p2, p1])[0].id, 5);
});

test("auth reactors switch saved profiles, fence stale RPC responses, and preserve profiles on logout", async () => {
  resetAuthEpochForTests();
  const { store, dispatched } = createFakeStore();
  const watcher = new Watcher(new Logger({ sinks: { console: false } }));

  const calls: string[] = [];
  let resolveFirst!: (val: any) => void;
  let callIndex = 0;

  registerAndroidAuthReactors(watcher, {
    isNativeAndroid: () => true,
    butlerdCall: (method, params) => {
      calls.push(`${method}:${JSON.stringify(params)}`);
      callIndex += 1;
      if (callIndex === 1) {
        return new Promise((resolve) => {
          resolveFirst = resolve;
        });
      }
      return Promise.resolve({
        profile: makeProfile(
          Number(params?.profileId),
          `user-${params?.profileId}`,
          "2026-07-01T00:00:00Z"
        ),
      });
    },
    resetOAuthSession: async () => {
      calls.push("resetOAuthSession");
    },
    resetDownloads: async () => {
      calls.push("resetDownloads");
    },
    refreshDownloads: () => {
      calls.push("refreshDownloads");
    },
    refreshCaves: () => {
      calls.push("refreshCaves");
    },
  });

  // Start switching to profile 11 (leaves RPC in flight)
  const slowSwitch = runAction(
    watcher,
    store,
    actions.useSavedLoginById({ profileId: 11 })
  );
  // Immediately switch to profile 22 before profile 11 resolves
  await runAction(watcher, store, actions.useSavedLoginById({ profileId: 22 }));
  // Now resolve the stale profile 11 response — authEpoch MUST fence it out!
  resolveFirst({
    profile: makeProfile(11, "stale-user", "2026-01-01T00:00:00Z"),
  });
  await slowSwitch;

  const succeeded = dispatched.filter((a) => a.type === "loginSucceeded");
  assert.equal(succeeded.length, 1);
  assert.equal(succeeded[0].payload.profile.id, 22);
  await runAction(watcher, store, succeeded[0]);
  assert.ok(calls.includes("refreshDownloads"));
  assert.ok(calls.includes("refreshCaves"));

  // Request logout clears session and downloads without calling Profile.Forget
  dispatched.length = 0;
  calls.length = 0;
  await runAction(watcher, store, actions.requestLogout({}));
  assert.ok(calls.includes("resetDownloads"));
  assert.ok(calls.includes("resetOAuthSession"));
  assert.ok(!calls.some((c) => c.startsWith("Profile.Forget")));
  assert.ok(dispatched.some((a) => a.type === "loggedOut"));
});

test("launchAndroidCave launches directly from valid exported SAF copy and falls back to app-private install", async () => {
  const { store } = createFakeStore();
  const cave = makeHtmlCave(42, "Space Game");
  const launchCalls: any[] = [];

  // Case 1: valid completed SAF export launches directly via SAF (no re-download, no internal fallback)
  const safRes = await launchAndroidCave(store, cave, {
    isNativeAndroid: () => true,
    butlerdCall: async () => ({ cave }),
    getStorageInfo: async () => {
      throw new Error("Should not need internal storage when SAF export is valid");
    },
    listInstalledFiles: async () => {
      throw new Error("Should not list internal files when SAF export is valid");
    },
    getAutoExportJob: () => makeExportJob({ gameId: 42, status: "completed" }),
    listSafExportedFiles: async () => ({
      ok: true,
      files: [{ relativePath: "build/index.html", sizeBytes: 1200 }],
      totalSizeBytes: 1200,
      errorCode: null,
      errorMessage: null,
    }),
    launchHtmlGame: async (opts) => {
      launchCalls.push(opts);
      return { launched: true, entryPath: opts.entryPath, source: "saf" };
    },
  });
  assert.equal(safRes.launched, true);
  assert.equal(safRes.source, "saf");
  assert.equal(launchCalls.length, 1);
  assert.equal(launchCalls[0].safFolderName, "Sample-HTML5-42");
  assert.equal(launchCalls[0].entryPath, "build/index.html");
  assert.equal(launchCalls[0].relativeSubdir, undefined);

  // Case 2: SAF export revoked/missing -> gracefully falls back to verified app-private copy
  launchCalls.length = 0;
  const fallbackRes = await launchAndroidCave(store, cave, {
    isNativeAndroid: () => true,
    butlerdCall: async () => ({ cave }),
    getStorageInfo: async () => ({
      installsPath:
        "/data/user/0/io.itch.unofficial.app/files/butler/installs",
      stagingPath: "/data/user/0/io.itch.unofficial.app/files/butler/staging",
      availableBytes: 100_000,
      totalBytes: 200_000,
    }),
    listInstalledFiles: async () => ({
      ok: true,
      rootPath:
        "/data/user/0/io.itch.unofficial.app/files/butler/installs/game-42",
      files: [{ relativePath: "index.html", sizeBytes: 512 }],
      totalFiles: 1,
      totalSizeBytes: 512,
      errorCode: null,
      errorMessage: null,
    }),
    getAutoExportJob: () => makeExportJob({ gameId: 42, status: "completed" }),
    listSafExportedFiles: async () => ({
      ok: false,
      files: [],
      totalSizeBytes: 0,
      errorCode: "PERMISSION_REVOKED",
      errorMessage: "Access revoked",
    }),
    launchHtmlGame: async (opts) => {
      launchCalls.push(opts);
      return { launched: true, entryPath: opts.entryPath, source: "internal" };
    },
  });
  assert.equal(fallbackRes.launched, true);
  assert.equal(fallbackRes.source, "internal");
  assert.equal(launchCalls[0].relativeSubdir, "game-42");
  assert.equal(launchCalls[0].entryPath, "index.html");
  assert.equal(launchCalls[0].safTreeUri, undefined);
});

test("ManageCave dual-copy model distinguishes states and removes SAF export independently of app-private install", async () => {
  const cave = makeHtmlCave(42);

  const none = deriveManageCopiesSummary({ cave, exportJob: null });
  assert.equal(none.internal.present, true);
  assert.equal(none.exported.state, "none");
  assert.equal(none.exported.canExportOrRetry, true);
  assert.equal(none.exported.canRemoveExport, false);
  assert.equal(none.preferredLaunchSource, "internal");

  const okSaf = deriveManageCopiesSummary({
    cave,
    exportJob: makeExportJob(),
    safCheck: {
      checked: true,
      ok: true,
      hasHtmlEntry: true,
      fileCount: 3,
      totalSizeBytes: 2048,
      errorMessage: null,
    },
  });
  assert.equal(okSaf.exported.state, "completed");
  assert.equal(okSaf.exported.canRemoveExport, true);
  assert.equal(okSaf.preferredLaunchSource, "saf");
  assert.equal(formatExportedCopyStateLabel("completed"), "Exported & accessible");

  const revoked = deriveManageCopiesSummary({
    cave,
    exportJob: makeExportJob(),
    safCheck: {
      checked: true,
      ok: false,
      hasHtmlEntry: false,
      fileCount: 0,
      totalSizeBytes: 0,
      errorMessage: "Permission revoked",
    },
  });
  assert.equal(revoked.exported.state, "invalid_or_revoked");
  assert.equal(revoked.preferredLaunchSource, "internal");

  const deletedCalls: Array<{ treeUri: string; folderName: string }> = [];
  const clearedIds: number[] = [];
  const removeRes = await removeExportedCopyOnly(
    {
      gameId: 42,
      treeUri:
        "content://com.android.externalstorage.documents/tree/primary%3AGames",
      folderName: "Sample-HTML5-42",
    },
    {
      deleteExportedDirectory: async (treeUri, folderName) => {
        deletedCalls.push({ treeUri, folderName });
        return { ok: true, deleted: true, errorCode: null, errorMessage: null };
      },
      clearJob: (id) => clearedIds.push(id),
    }
  );
  assert.equal(removeRes.ok, true);
  assert.equal(deletedCalls.length, 1);
  assert.deepEqual(clearedIds, [42]);
});

test("static source contracts enforce Phase 3I embedded browser, SAF subdir, and layout fixes", () => {
  const root = process.cwd();

  const embedded = fs.readFileSync(
    path.join(
      root,
      "android/app/src/main/kotlin/io/itch/unofficial/app/browser/EmbeddedBrowserController.kt"
    ),
    "utf8"
  );
  assert.ok(embedded.includes("setAcceptThirdPartyCookies(this, true)"));
  assert.ok(embedded.includes("CookieManager.getInstance().flush()"));
  assert.ok(!embedded.includes("itch-android-browser"));
  const embeddedCode = embedded
    .split("\n")
    .filter((l) => !l.trim().startsWith("*") && !l.trim().startsWith("//"))
    .join("\n");
  assert.ok(!embeddedCode.includes("@JavascriptInterface"));
  assert.ok(!embeddedCode.includes("addJavascriptInterface"));
  assert.ok(embedded.includes("isClickable = false"));
  assert.ok(embedded.includes("isFocusable = false"));
  assert.ok(embedded.includes("override fun onCreateWindow("));

  const safOps = fs.readFileSync(
    path.join(
      root,
      "android/app/src/main/kotlin/io/itch/unofficial/app/SafFileOperations.kt"
    ),
    "utf8"
  );
  assert.ok(!safOps.includes("DocumentFile.fromTreeUri(appContext, parentDirUri)"));
  assert.ok(safOps.includes("fun listExportedFiles("));
  assert.ok(safOps.includes("fun openExportedAssetStream("));
  assert.ok(safOps.includes("fun deleteExportedDirectory("));

  const browserPage = fs.readFileSync(
    path.join(root, "src/web/BrowserPage.tsx"),
    "utf8"
  );
  assert.ok(browserPage.includes("visibilitySeqRef"));
  assert.ok(browserPage.includes("next.tabId !== tab"));
  assert.ok(browserPage.includes("!visibleRef.current"));
  assert.ok(browserPage.includes("overlayHiddenRef.current"));
  assert.ok(browserPage.includes("!next.visible"));

  const layout = fs.readFileSync(path.join(root, "src/web/Layout.tsx"), "utf8");
  assert.ok(layout.includes("tryConsumeEmbeddedBrowserBack(activeTabId)"));

  const css = fs.readFileSync(
    path.join(root, "src/web/android-mobile.css"),
    "utf8"
  );
  assert.ok(css.includes("@media (orientation: landscape) and (max-height: 580px)"));
  assert.ok(css.includes("text-overflow: ellipsis"));
  assert.ok(css.includes("flex-wrap: nowrap"));
});

test("single BrowserBar, viewport width clamping, per-tab WebView isolation, and Explore/drawer sync", async () => {
  const {
    areBrowserUrlsEquivalent,
    computeEmbeddedViewportBounds,
    registerEmbeddedBrowserBackConsumer,
    resetEmbeddedBrowserCoordStateForTests,
    resolveShowTargetUrl,
    tryConsumeEmbeddedBrowserBack,
  } = await import("./embedded-browser-state");

  // 1. Per-tab back consumers never cross-talk between tabs.
  resetEmbeddedBrowserCoordStateForTests();
  const calls: string[] = [];
  const unregA = registerEmbeddedBrowserBackConsumer(() => {
    calls.push("tab-a");
    return true;
  }, "tab-a");
  const unregB = registerEmbeddedBrowserBackConsumer(() => {
    calls.push("tab-b");
    return false;
  }, "tab-b");
  assert.equal(tryConsumeEmbeddedBrowserBack("tab-a"), true);
  assert.equal(tryConsumeEmbeddedBrowserBack("tab-b"), false);
  assert.equal(tryConsumeEmbeddedBrowserBack("tab-c"), false);
  assert.deepEqual(calls, ["tab-a", "tab-b"]);
  unregA();
  assert.equal(tryConsumeEmbeddedBrowserBack("tab-a"), false);
  unregB();

  // 2. Viewport bounds strictly clamp to the visible screen size (no right-edge overflow).
  assert.deepEqual(
    computeEmbeddedViewportBounds(
      { left: 240, top: 80, width: 900, height: 500 },
      2,
      { width: 800, height: 480 }
    ),
    { x: 240, y: 80, width: 560, height: 400, scale: 2 }
  );

  // 3. Explore / drawer close target resolution always loads the requested URL on
  //    fresh mount or route mismatch, and skips reloading on same-page drawer toggle.
  assert.equal(areBrowserUrlsEquivalent("https://itch.io", "https://itch.io/"), true);
  assert.equal(
    resolveShowTargetUrl({
      resolvedRouteUrl: "https://itch.io",
      lastWebViewUrl: "https://creator.itch.io/game",
      forceInitialLoad: true,
    }),
    "https://itch.io"
  );
  assert.equal(
    resolveShowTargetUrl({
      resolvedRouteUrl: "https://itch.io",
      lastWebViewUrl: "https://itch.io/",
      forceInitialLoad: false,
    }),
    undefined
  );
  assert.equal(
    resolveShowTargetUrl({
      resolvedRouteUrl: "https://itch.io",
      lastWebViewUrl: "https://creator.itch.io/game",
      forceInitialLoad: false,
    }),
    "https://itch.io"
  );

  // 4. Static invariants: no duplicate nav buttons in BrowserPage, per-tab plugin map,
  //    and zero @JavascriptInterface / addJavascriptInterface in EmbeddedBrowserController.
  const root = process.cwd();
  const browserPage = fs.readFileSync(
    path.join(root, "src/web/BrowserPage.tsx"),
    "utf8"
  );
  assert.ok(browserPage.includes("<BrowserBar />"));
  assert.ok(!browserPage.includes("android-embedded-browser-bar"));
  assert.ok(!browserPage.includes('icon="arrow-left"'));
  assert.ok(!browserPage.includes('icon="arrow-right"'));
  assert.ok(browserPage.includes("next.tabId !== tab"));
  assert.ok(browserPage.includes("tabId: tab"));

  const plugin = fs.readFileSync(
    path.join(
      root,
      "android/app/src/main/kotlin/io/itch/unofficial/app/ItchNativeBridgePlugin.kt"
    ),
    "utf8"
  );
  assert.ok(plugin.includes("private val embeddedBrowsers = LinkedHashMap<String, EmbeddedBrowserController>"));
  assert.ok(plugin.includes('put("tabId", snapshot.tabId)'));
  assert.ok(plugin.includes("if (id != tabId && other.isCurrentlyVisible())"));

  const css = fs.readFileSync(
    path.join(root, "src/web/android-mobile.css"),
    "utf8"
  );
  assert.ok(css.includes(".android-hub-shell .meat-tab section"));
  assert.ok(css.includes("min-width: 0;"));
  assert.ok(css.includes("max-width: 100%;"));
  assert.ok(!css.includes(".android-embedded-browser-bar"));
});
