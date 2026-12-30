import { actions } from "common/actions";
import type { Cave, Collection, Game } from "common/butlerd/messages";
import { formatUploadTitle } from "common/format/upload";
import type { TypedModal } from "common/modals";
import type {
  GameCollectionsParams,
  GameCollectionsResponse,
  ManageGameParams,
} from "common/modals/types";
import type { Store } from "common/types";
import { Watcher } from "common/util/watcher";
import modals from "../modals";
import {
  getAutoExportJobForGame,
  getRelativeInstallSubdir,
  type AutoSafExportJob,
} from "../auto-saf-export";
import { isHtmlUpload, resolveHtmlEntryPoint } from "../html-game";
import {
  androidBridge,
  isAndroidNative,
  type AndroidListInstalledFilesResult,
  type AndroidStorageInfo,
  type LaunchHtmlGameOptions,
  type SafExportedFilesResult,
} from "../native-bridge";
import { sanitizeUserErrorMessage } from "./downloads";

export interface DialogLaunchReactorDeps {
  isNativeAndroid: () => boolean;
  butlerdCall: <T = any>(
    method: string,
    params?: Record<string, unknown>
  ) => Promise<T>;
  getStorageInfo: () => Promise<AndroidStorageInfo>;
  listInstalledFiles: (
    relativeSubdir?: string
  ) => Promise<AndroidListInstalledFilesResult>;
  listSafExportedFiles?: (
    treeUri: string,
    folderName: string
  ) => Promise<SafExportedFilesResult>;
  getAutoExportJob?: (gameId: number) => AutoSafExportJob | null;
  launchHtmlGame: (options: LaunchHtmlGameOptions) => Promise<unknown>;
}

const defaultDeps: DialogLaunchReactorDeps = {
  isNativeAndroid: isAndroidNative,
  butlerdCall: (method, params) => androidBridge.butlerdCall(method, params),
  getStorageInfo: () => androidBridge.getDownloadStorageInfo(),
  listInstalledFiles: (relativeSubdir) =>
    androidBridge.listInstalledAndroidFiles(relativeSubdir),
  listSafExportedFiles: (treeUri, folderName) =>
    androidBridge.safListExportedFiles(treeUri, folderName),
  getAutoExportJob: (gameId) => getAutoExportJobForGame(gameId),
  launchHtmlGame: (options) => androidBridge.launchHtmlGame(options),
};

function openErrorDialog(
  store: Store,
  title: string | string[],
  message: string,
  rawError?: unknown
) {
  store.dispatch(
    actions.openModal(
      modals.showError.make({
        wind: "root",
        title,
        message,
        widgetParams: {
          rawError: rawError ?? new Error(message),
          log: "",
        },
        buttons: ["ok"],
      })
    )
  );
}

/**
 * Attempts to launch an installed Android cave if it is an HTML5 game.
 * Checks a completed exported SAF copy first (launching directly through
 * `ContentResolver` streaming with zero re-download), and falls back cleanly
 * to the verified app-private Butler installation if the export is absent,
 * incomplete, invalid, or revoked.
 */
export async function launchAndroidCave(
  store: Store,
  caveInput: Cave | { id: string; game?: Game },
  deps: DialogLaunchReactorDeps = defaultDeps
): Promise<{ launched: boolean; source?: "saf" | "internal"; reason?: string }> {
  if (!deps.isNativeAndroid()) {
    const reason =
      "Launching installed games is only available inside the Android app.";
    store.dispatch(actions.statusMessage({ message: reason }));
    return { launched: false, reason };
  }

  const profileId = store.getState().profile.profile?.id;
  let cave: Cave | undefined =
    "installInfo" in caveInput && caveInput.installInfo?.installFolder
      ? caveInput
      : undefined;

  if (!cave || !cave.upload || !cave.installInfo?.installFolder) {
    try {
      const fetched = await deps.butlerdCall<{ cave?: Cave }>("Fetch.Cave", {
        caveId: caveInput.id,
        profileId,
      });
      if (fetched?.cave) {
        cave = fetched.cave;
      }
    } catch (err) {
      const reason = sanitizeUserErrorMessage(
        err,
        "Could not load installed game details from Butler."
      );
      openErrorDialog(store, "Launch failed", reason, err);
      return { launched: false, reason };
    }
  }

  if (!cave) {
    const reason = "Installed game metadata could not be found.";
    store.dispatch(actions.statusMessage({ message: reason }));
    return { launched: false, reason };
  }

  const upload = cave.upload;
  const hasDesktopPlatform = Boolean(
    upload?.platforms?.windows ||
      upload?.platforms?.linux ||
      upload?.platforms?.osx
  );

  // Never pretend Windows/Linux/macOS desktop executables can run on Android.
  if (upload && !isHtmlUpload(upload) && hasDesktopPlatform) {
    const title = cave.game?.title || "This game";
    const reason = `${title} is a desktop binary and cannot run natively on Android. You can manage, update, export, or uninstall its files.`;
    openErrorDialog(store, title, reason);
    return { launched: false, reason };
  }

  const gameId = cave.game?.id ?? 0;
  const title = cave.game?.title || "HTML5 Game";

  // 1. Prefer a valid completed exported SAF installation if present.
  const exportJob =
    gameId > 0 && deps.getAutoExportJob ? deps.getAutoExportJob(gameId) : null;
  if (
    exportJob &&
    exportJob.status === "completed" &&
    exportJob.treeUri &&
    exportJob.folderName &&
    deps.listSafExportedFiles
  ) {
    try {
      const safListed = await deps.listSafExportedFiles(
        exportJob.treeUri,
        exportJob.folderName
      );
      if (safListed.ok && safListed.files.length > 0) {
        const safEntry = resolveHtmlEntryPoint(safListed.files);
        if (safEntry) {
          await deps.launchHtmlGame({
            gameId,
            title,
            safTreeUri: exportJob.treeUri,
            safFolderName: exportJob.folderName,
            entryPath: safEntry,
          });
          return { launched: true, source: "saf" };
        }
      }
    } catch {
      // Exported SAF copy unavailable/revoked — fall back cleanly to app-private copy.
    }
  }

  // 2. Fallback to the verified app-private Butler installation.
  let storage: AndroidStorageInfo;
  try {
    storage = await deps.getStorageInfo();
  } catch (err) {
    const reason = sanitizeUserErrorMessage(
      err,
      "Could not inspect Android app-private storage."
    );
    openErrorDialog(store, cave.game?.title || "Launch failed", reason, err);
    return { launched: false, reason };
  }

  const subdir = getRelativeInstallSubdir(
    cave.installInfo?.installFolder,
    storage.installsPath
  );
  if (!subdir) {
    const reason =
      "Could not locate the installed game folder inside Android app-private storage.";
    openErrorDialog(store, cave.game?.title || "Launch failed", reason);
    return { launched: false, reason };
  }

  let listed: AndroidListInstalledFilesResult;
  try {
    listed = await deps.listInstalledFiles(subdir);
  } catch (err) {
    const reason = sanitizeUserErrorMessage(
      err,
      "Could not list installed game files."
    );
    openErrorDialog(store, cave.game?.title || "Launch failed", reason, err);
    return { launched: false, reason };
  }

  if (!listed.ok) {
    const reason =
      listed.errorMessage || "Could not read installed game files.";
    openErrorDialog(store, cave.game?.title || "Launch failed", reason);
    return { launched: false, reason };
  }

  const entryPath = resolveHtmlEntryPoint(listed.files);
  if (!entryPath) {
    const displayTitle = cave.game?.title || "This game";
    const reason = isHtmlUpload(upload)
      ? "No valid HTML entry file (such as index.html) was found inside the installed game folder."
      : `${displayTitle} does not contain a runnable HTML5 entry point for Android.`;
    openErrorDialog(store, displayTitle, reason);
    return { launched: false, reason };
  }

  try {
    await deps.launchHtmlGame({
      gameId,
      title,
      relativeSubdir: subdir,
      entryPath,
    });
    return { launched: true, source: "internal" };
  } catch (err) {
    const reason = sanitizeUserErrorMessage(
      err,
      "Could not launch the HTML5 game player."
    );
    openErrorDialog(store, cave.game?.title || "Launch failed", reason, err);
    return { launched: false, reason };
  }
}

export function registerAndroidDialogAndLaunchReactors(
  watcher: Watcher,
  deps: DialogLaunchReactorDeps = defaultDeps
): void {
  let pendingCollectionsRequest: { gameId: number } | null = null;

  // Reuse original desktop GameCollections dialog backed by real Butler RPCs.
  watcher.on(actions.openGameCollectionsDialog, async (store, action) => {
    const { gameId } = action.payload;
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: "Collections require the Android Butler service.",
        })
      );
      return;
    }
    if (pendingCollectionsRequest?.gameId === gameId) {
      return;
    }

    const collectionsDialogs = () =>
      (store.getState().winds.root?.modals ?? []).filter(
        (
          modal
        ): modal is TypedModal<
          GameCollectionsParams,
          GameCollectionsResponse
        > => modal.widget === modals.gameCollections.key
      );

    if (
      collectionsDialogs().some(
        (modal) => modal.unclosable || modal.widgetParams.game.id === gameId
      )
    ) {
      return;
    }

    const request = { gameId };
    pendingCollectionsRequest = request;
    let game: Game | undefined;
    try {
      const result = await deps.butlerdCall<{ game?: Game }>("Fetch.Game", {
        gameId,
      });
      if (pendingCollectionsRequest !== request) {
        return;
      }
      game = result?.game;
    } catch (err) {
      store.dispatch(
        actions.statusMessage({
          message: sanitizeUserErrorMessage(
            err,
            "Could not load game details for collections."
          ),
        })
      );
      return;
    } finally {
      if (pendingCollectionsRequest === request) {
        pendingCollectionsRequest = null;
      }
    }

    if (!game) {
      store.dispatch(
        actions.statusMessage({
          message: "Game details could not be loaded.",
        })
      );
      return;
    }

    const existing = collectionsDialogs();
    if (existing.some((modal) => modal.unclosable)) {
      return;
    }
    for (const modal of existing) {
      store.dispatch(
        actions.modalClosed({ wind: "root", id: modal.id, response: null })
      );
    }

    store.dispatch(
      actions.openModal(
        modals.gameCollections.make({
          wind: "root",
          title: ["collection.dialog.title"],
          message: "",
          widgetParams: { game },
        })
      )
    );
  });

  watcher.on(actions.requestCollectionDelete, async (store, action) => {
    const { collectionId, tab } = action.payload;
    const profileId = store.getState().profile.profile?.id;
    if (!profileId || !deps.isNativeAndroid()) {
      return;
    }
    try {
      const res = await deps.butlerdCall<{ collection?: Collection }>(
        "Fetch.Collection",
        {
          profileId,
          collectionId,
        }
      );
      if (!res?.collection) {
        return;
      }
      store.dispatch(
        actions.openModal(
          modals.confirmDeleteCollection.make({
            wind: "root",
            title: ["prompt.delete_collection.title"],
            message: "",
            widgetParams: { collection: res.collection, tab },
          })
        )
      );
    } catch (err) {
      store.dispatch(
        actions.statusMessage({
          message: sanitizeUserErrorMessage(
            err,
            "Could not load collection details."
          ),
        })
      );
    }
  });

  watcher.on(actions.deleteCollection, async (store, action) => {
    const { collectionId, tab } = action.payload;
    const profileId = store.getState().profile.profile?.id;
    if (!profileId || !deps.isNativeAndroid()) {
      return;
    }
    try {
      await deps.butlerdCall("Collections.Delete", {
        profileId,
        collectionId,
      });
    } catch (err) {
      openErrorDialog(
        store,
        ["prompt.delete_collection.title"],
        sanitizeUserErrorMessage(err, "Could not delete collection."),
        err
      );
      return;
    }
    store.dispatch(actions.collectionsChanged({}));
    if (tab) {
      store.dispatch(
        actions.evolveTab({
          wind: "root",
          tab,
          url: "itch://collections",
          replace: true,
        })
      );
    }
  });

  // Reuse original desktop ManageGame dialog.
  watcher.on(actions.manageGame, async (store, action) => {
    const { game } = action.payload;
    if (!deps.isNativeAndroid()) {
      store.dispatch(
        actions.statusMessage({
          message: "Game management requires the Android Butler service.",
        })
      );
      return;
    }
    try {
      const res = await deps.butlerdCall<{ items?: Cave[] }>("Fetch.Caves", {
        filters: { gameId: game.id },
        profileId: store.getState().profile.profile?.id,
      });
      const widgetParams: ManageGameParams = {
        game,
        caves: Array.isArray(res?.items) ? res.items : [],
      };
      store.dispatch(
        actions.openModal(
          modals.manageGame.make({
            wind: "root",
            title: game.title,
            message: "",
            buttons: [
              {
                label: ["prompt.action.close"],
                className: "secondary",
                left: true,
              },
              {
                icon: "install",
                label: ["prompt.manage_game.install_other"],
                action: actions.queueGameInstall({ game }),
              },
            ],
            widgetParams,
          })
        )
      );
    } catch (err) {
      store.dispatch(
        actions.statusMessage({
          message: sanitizeUserErrorMessage(
            err,
            "Could not load installed entries for this game."
          ),
        })
      );
    }
  });

  // Reuse original desktop ManageCave dialog.
  watcher.on(actions.manageCave, async (store, action) => {
    const { caveId, fromManageGame } = action.payload;
    if (!deps.isNativeAndroid()) {
      return;
    }
    try {
      const res = await deps.butlerdCall<{ cave?: Cave }>("Fetch.Cave", {
        caveId,
        profileId: store.getState().profile.profile?.id,
      });
      const cave = res?.cave;
      if (!cave) {
        return;
      }
      store.dispatch(
        actions.openModal(
          modals.manageCave.make({
            wind: "root",
            title: `${cave.game.title} - ${formatUploadTitle(cave.upload)}`,
            message: "",
            widgetParams: {
              cave,
              fromManageGame,
            },
          })
        )
      );
    } catch (err) {
      store.dispatch(
        actions.statusMessage({
          message: sanitizeUserErrorMessage(
            err,
            "Could not load installed game details."
          ),
        })
      );
    }
  });

  // Real Android launch handler (HTML5 games launch in isolated HtmlGameActivity;
  // desktop binaries show an honest explanation instead of re-downloading).
  watcher.on(actions.queueLaunch, async (store, action) => {
    await launchAndroidCave(store, action.payload.cave, deps);
  });

  // Reinstall opens the official PlanInstall flow or guides user on game page.
  watcher.on(actions.queueCaveReinstall, async (store, action) => {
    const { caveId } = action.payload;
    if (!deps.isNativeAndroid()) {
      return;
    }
    try {
      const res = await deps.butlerdCall<{ cave?: Cave }>("Fetch.Cave", {
        caveId,
        profileId: store.getState().profile.profile?.id,
      });
      if (res?.cave?.game) {
        store.dispatch(
          actions.queueGameInstall({
            game: res.cave.game,
            uploadId: res.cave.upload?.id,
          })
        );
      }
    } catch (err) {
      store.dispatch(
        actions.statusMessage({
          message: sanitizeUserErrorMessage(err, "Could not start reinstall."),
        })
      );
    }
  });

  watcher.on(actions.exploreCave, async (store) => {
    store.dispatch(
      actions.statusMessage({
        message:
          "Files are stored inside Android app-private storage. Use the game page or Install Locations to export a copy via SAF.",
      })
    );
  });

  watcher.on(actions.switchVersionCaveRequest, async (store) => {
    store.dispatch(
      actions.statusMessage({
        message:
          "Version switching is not yet available on Android. Reinstall from the game dialog to pick another upload.",
      })
    );
  });

  watcher.on(actions.showGameUpdate, async (store, action) => {
    const { update } = action.payload;
    if (update.direct && update.choices.length > 0) {
      store.dispatch(
        actions.queueGameUpdate({
          update,
          choice: update.choices[0],
        })
      );
      return;
    }
    if (update.game) {
      store.dispatch(
        actions.queueGameInstall({
          game: update.game,
        })
      );
    }
  });

  watcher.on(actions.checkForGameUpdate, async (store, action) => {
    if (!deps.isNativeAndroid()) {
      return;
    }
    const { caveId, suppressNotification } = action.payload;
    try {
      const res = await deps.butlerdCall<{
        updates?: any[];
      }>("CheckUpdate", {
        caveIds: [caveId],
      });
      const found = Array.isArray(res?.updates) ? res.updates[0] : null;
      if (found) {
        store.dispatch(
          actions.gameUpdateAvailable({
            update: found,
          })
        );
      } else if (!suppressNotification) {
        store.dispatch(
          actions.statusMessage({
            message: "This game is up to date.",
          })
        );
      }
    } catch (err) {
      if (!suppressNotification) {
        store.dispatch(
          actions.statusMessage({
            message: sanitizeUserErrorMessage(
              err,
              "Could not check for updates."
            ),
          })
        );
      }
    }
  });
}
