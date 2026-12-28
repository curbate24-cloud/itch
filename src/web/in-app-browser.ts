import { inAppBrowser, type InAppBrowserResult } from "./bridge";

export const DEFAULT_ITCH_HOME_URL = "https://itch.io/";

export interface ItchQuickLink {
  id: string;
  label: string;
  url: string;
  icon: string;
}

export const ITCH_QUICK_LINKS: ItchQuickLink[] = [
  { id: "home", label: "itch.io Home", url: "https://itch.io/", icon: "earth" },
  {
    id: "top",
    label: "Top Games",
    url: "https://itch.io/games/top-sellers",
    icon: "star",
  },
  {
    id: "free",
    label: "Free Games",
    url: "https://itch.io/games/free",
    icon: "download",
  },
  {
    id: "android",
    label: "Android Games",
    url: "https://itch.io/games/platform-android",
    icon: "tag",
  },
  {
    id: "html5",
    label: "HTML5 Web Games",
    url: "https://itch.io/games/platform-web",
    icon: "html5",
  },
  { id: "jams", label: "Game Jams", url: "https://itch.io/jams", icon: "fire" },
];

const ALLOWED_DOMAINS = ["itch.io", "itch.zone", "hwcdn.net"];

export function isItchAllowedHost(rawHost: string): boolean {
  const host = rawHost.trim().toLowerCase().replace(/\.+$/, "");
  if (!host || host.includes("@") || host.includes(" ")) {
    return false;
  }
  return ALLOWED_DOMAINS.some(
    (domain) => host === domain || host.endsWith(`.${domain}`)
  );
}

/**
 * Validates and normalizes user-entered URLs before launching the isolated
 * native `ItchBrowserActivity`. Returns null for non-itch hosts or unsafe schemes.
 */
export function normalizeItchBrowserUrl(
  rawInput: string | null | undefined
): string | null {
  if (!rawInput || typeof rawInput !== "string") {
    return DEFAULT_ITCH_HOME_URL;
  }
  const trimmed = rawInput.trim();
  if (!trimmed) {
    return DEFAULT_ITCH_HOME_URL;
  }
  if (/[\u0000-\u001F\u007F]/.test(trimmed)) {
    return null;
  }

  let candidate = trimmed;
  if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(candidate)) {
    candidate = `https://${candidate}`;
  }

  let parsed: URL;
  try {
    parsed = new URL(candidate);
  } catch {
    return null;
  }

  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    return null;
  }
  if (parsed.username || parsed.password) {
    return null;
  }
  if (!isItchAllowedHost(parsed.hostname)) {
    return null;
  }

  parsed.protocol = "https:";
  return parsed.toString();
}

export async function openItchInAppBrowser(
  rawUrl?: string | null
): Promise<InAppBrowserResult> {
  const normalized = normalizeItchBrowserUrl(rawUrl);
  if (!normalized) {
    throw new Error(
      "Only https:// itch.io links can be opened in the in-app browser."
    );
  }
  return inAppBrowser.open({ url: normalized });
}
