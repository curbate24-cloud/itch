import { actions } from "common/actions";
import type { Game } from "common/butlerd/messages";
import type { MenuItem, MenuTemplate, TabPage } from "common/types";
import { urlForGame } from "common/util/navigation";

export interface ActiveContextMenu {
  id: number;
  title?: string;
  template: MenuTemplate;
  clientX: number;
  clientY: number;
}

type MenuListener = (menu: ActiveContextMenu | null) => void;

let nextMenuId = 1;
let activeMenu: ActiveContextMenu | null = null;
const listeners = new Set<MenuListener>();

function emitMenuChange(): void {
  for (const listener of listeners) {
    listener(activeMenu);
  }
}

export function getActiveContextMenu(): ActiveContextMenu | null {
  return activeMenu;
}

export function showContextMenu(params: {
  title?: string;
  template: MenuTemplate;
  clientX?: number;
  clientY?: number;
}): ActiveContextMenu {
  activeMenu = {
    id: nextMenuId++,
    title: params.title,
    template: params.template,
    clientX: typeof params.clientX === "number" ? params.clientX : 0,
    clientY: typeof params.clientY === "number" ? params.clientY : 0,
  };
  emitMenuChange();
  return activeMenu;
}

export function closeContextMenu(): void {
  if (!activeMenu) {
    return;
  }
  activeMenu = null;
  emitMenuChange();
}

export function subscribeContextMenu(listener: MenuListener): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function resetContextMenuForTests(): void {
  activeMenu = null;
  listeners.clear();
  nextMenuId = 1;
}

/**
 * Bounds-checked tab history navigation helper matching Electron's
 * `src/main/reactors/web-contents.ts` contract.
 */
export function computeTargetHistoryIndex(
  currentIndex: number,
  historyLength: number,
  targetIndex: number
): number | null {
  if (historyLength <= 0) {
    return null;
  }
  if (!Number.isInteger(targetIndex)) {
    return null;
  }
  if (targetIndex < 0 || targetIndex >= historyLength) {
    return null;
  }
  if (targetIndex === currentIndex) {
    return null;
  }
  return targetIndex;
}

export function computeBackIndex(
  currentIndex: number,
  historyLength: number
): number | null {
  return computeTargetHistoryIndex(currentIndex, historyLength, currentIndex - 1);
}

export function computeForwardIndex(
  currentIndex: number,
  historyLength: number
): number | null {
  return computeTargetHistoryIndex(currentIndex, historyLength, currentIndex + 1);
}

const KNOWN_MENU_LABELS: Record<string, string> = {
  "menu.file.preferences": "Preferences",
  "menu.file.downloads": "Downloads",
  "menu.file.close_tab": "Close tab",
  "menu.file.new_tab": "New tab",
  "menu.help.help": "Help",
  "menu.account.change_user": "Change user / Sign out",
  "sidebar.explore": "Explore",
  "sidebar.library": "Library",
  "sidebar.owned": "Owned",
  "sidebar.installed": "Installed",
  "sidebar.downloads": "Downloads",
  "sidebar.preferences": "Preferences",
  "install_locations.manage": "Manage install locations",
  "browser.popout": "Open in browser",
  "browser.back": "Back",
  "browser.forward": "Forward",
  "browser.reload": "Reload",
  "preferences.install_location.navigate": "Open location",
  "preferences.install_location.delete": "Remove location",
  "grid.item.view_details": "View game details",
  "grid.item.install": "Download & Install",
  "grid.item.open_in_browser": "Open store page",
  "grid.item.check_for_update": "Check for updates",
  "preferences.check_for_updates": "Check for game updates",
};

export function resolveMenuItemLabel(item: MenuItem): string {
  if (typeof item.label === "string" && item.label.trim().length > 0) {
    return item.label;
  }
  const loc = item.localizedLabel;
  if (typeof loc === "string" && loc.length > 0) {
    return KNOWN_MENU_LABELS[loc] ?? loc;
  }
  if (Array.isArray(loc) && typeof loc[0] === "string") {
    const key = loc[0];
    return KNOWN_MENU_LABELS[key] ?? key;
  }
  return "";
}

export function buildAndroidUserMenuTemplate(wind = "root"): MenuTemplate {
  return [
    {
      id: "android-user-downloads",
      label: "Downloads",
      localizedLabel: ["sidebar.downloads"],
      action: actions.navigate({ wind, url: "itch://downloads" }),
    },
    {
      id: "android-user-library",
      label: "My Library",
      localizedLabel: ["sidebar.library"],
      action: actions.navigate({ wind, url: "itch://library/owned" }),
    },
    {
      id: "android-user-installed",
      label: "Installed Games",
      localizedLabel: ["sidebar.installed"],
      action: actions.navigate({ wind, url: "itch://library/installed" }),
    },
    {
      id: "android-user-locations",
      label: "Manage Install Locations",
      localizedLabel: ["install_locations.manage"],
      action: actions.navigate({ wind, url: "itch://locations" }),
    },
    { type: "separator" },
    {
      id: "android-user-preferences",
      label: "Preferences",
      localizedLabel: ["menu.file.preferences"],
      action: actions.navigate({ wind, url: "itch://preferences" }),
    },
    {
      id: "android-user-updates",
      label: "Check for Game Updates",
      action: actions.checkForGameUpdates({}),
    },
    {
      id: "android-user-help",
      label: "Help",
      localizedLabel: ["menu.help.help"],
      action: actions.openInExternalBrowser({
        url: "https://itch.io/docs/itch/",
      }),
    },
    { type: "separator" },
    {
      id: "android-user-logout",
      label: "Change User / Sign Out",
      localizedLabel: ["menu.account.change_user"],
      action: actions.changeUser({}),
    },
  ];
}

export function buildAndroidGameContextMenuTemplate(params: {
  game: Game;
  isInstalled: boolean;
  wind?: string;
}): MenuTemplate {
  const wind = params.wind ?? "root";
  const { game, isInstalled } = params;
  const items: MenuTemplate = [
    {
      id: "android-game-details",
      label: isInstalled ? "Manage Installed Game" : "View Game Details",
      action: actions.navigate({
        wind,
        url: urlForGame(game.id),
      }),
    },
    {
      id: "android-game-install",
      label: isInstalled ? "Download / Reinstall" : "Download & Install",
      action: actions.queueGameInstall({ game }),
    },
  ];

  items.push({
    id: "android-game-collections",
    label: "Add to Collection",
    action: actions.openGameCollectionsDialog({ gameId: game.id }),
  });

  if (isInstalled) {
    items.push({
      id: "android-game-manage",
      label: "Manage Game",
      action: actions.manageGame({ game }),
    });
  }

  if (game.url && /^https?:\/\//i.test(game.url)) {
    items.push({
      id: "android-game-store",
      label: "Open Store Page in Browser",
      action: actions.openInExternalBrowser({ url: game.url }),
    });
  }

  items.push({ type: "separator" });
  items.push({
    id: "android-game-locations",
    label: "Manage Install Locations",
    action: actions.navigate({ wind, url: "itch://locations" }),
  });

  return items;
}

export function buildHistoryMenuTemplate(params: {
  history: TabPage[];
  currentIndex: number;
  direction: "back" | "forward";
  wind: string;
  tab: string;
}): MenuTemplate {
  const { history, currentIndex, direction, wind, tab } = params;
  const indices: number[] = [];
  if (direction === "back") {
    for (let i = currentIndex - 1; i >= 0; i--) {
      indices.push(i);
    }
  } else {
    for (let i = currentIndex + 1; i < history.length; i++) {
      indices.push(i);
    }
  }

  return indices.slice(0, 12).map((index) => {
    const page = history[index];
    return {
      id: `history-${index}`,
      label: page?.url || `Page ${index + 1}`,
      action: actions.tabGoToIndex({ wind, tab, index }),
    };
  });
}

export function resolveAndroidTopbarTitle(
  url: string,
  pageLabel?: string
): string {
  if (pageLabel && pageLabel.trim().length > 0) {
    return pageLabel.trim();
  }
  if (!url || url === "itch://new-tab") {
    return "itch";
  }
  if (url.startsWith("itch://featured")) {
    return "Explore";
  }
  if (url.startsWith("itch://downloads")) {
    return "Downloads";
  }
  if (url.startsWith("itch://preferences")) {
    return "Preferences";
  }
  if (url.startsWith("itch://locations")) {
    return "Install Locations";
  }
  if (url.startsWith("itch://library/installed")) {
    return "Installed";
  }
  if (url.startsWith("itch://library")) {
    return "Library";
  }
  if (url.startsWith("itch://collections")) {
    return "Collections";
  }
  if (url.startsWith("itch://games/")) {
    return "Game Details";
  }
  if (url.startsWith("itch://caves/")) {
    return "Installed Game";
  }
  if (/^https?:\/\//i.test(url)) {
    try {
      const parsed = new URL(url);
      return parsed.hostname.replace(/^www\./, "");
    } catch {
      return "Web Page";
    }
  }
  return "itch";
}

export function filterAndroidContextTemplate(template: MenuTemplate): MenuTemplate {
  const filtered: MenuTemplate = [];
  for (const item of template) {
    if (!item) continue;
    // Strip desktop-only DevTools action on Android menus.
    if (item.action?.type === "openDevTools") {
      continue;
    }
    if (item.type === "separator") {
      if (
        filtered.length === 0 ||
        filtered[filtered.length - 1].type === "separator"
      ) {
        continue;
      }
    }
    filtered.push(item);
  }
  while (
    filtered.length > 0 &&
    filtered[filtered.length - 1].type === "separator"
  ) {
    filtered.pop();
  }
  return filtered;
}
