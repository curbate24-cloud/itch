import type { Profile } from "common/butlerd/messages";

/**
 * Non-secret local UI preference tracking for saved Butler profiles on Android.
 *
 * Security invariant:
 * - Stores ONLY numeric `lastActiveProfileId` and boolean `explicitlyLoggedOut`.
 * - NEVER stores passwords, OAuth authorization codes, PKCE verifiers, API keys,
 *   access tokens, refresh tokens, or session cookies.
 * - Actual authenticated profile credentials remain solely inside Butler's
 *   app-private database on Android (protected by `allowBackup="false"`).
 */

export const PROFILE_SESSION_STORAGE_KEY = "itch.android.profileSession.v1";

export interface ProfileSessionPrefs {
  lastActiveProfileId: number | null;
  explicitlyLoggedOut: boolean;
}

export interface KeyValueStorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

export const DEFAULT_PROFILE_SESSION_PREFS: ProfileSessionPrefs = {
  lastActiveProfileId: null,
  explicitlyLoggedOut: false,
};

function getDefaultStorage(): KeyValueStorageLike | null {
  try {
    if (typeof window !== "undefined" && window.localStorage) {
      return window.localStorage;
    }
  } catch {
    // Ignore storage access errors (e.g. restricted web context or tests).
  }
  return null;
}

export function isSafeProfileId(value: unknown): value is number {
  return (
    typeof value === "number" &&
    Number.isInteger(value) &&
    Number.isFinite(value) &&
    value > 0
  );
}

export function readProfileSessionPrefs(
  storage: KeyValueStorageLike | null = getDefaultStorage()
): ProfileSessionPrefs {
  if (!storage) {
    return { ...DEFAULT_PROFILE_SESSION_PREFS };
  }
  try {
    const raw = storage.getItem(PROFILE_SESSION_STORAGE_KEY);
    if (!raw) {
      return { ...DEFAULT_PROFILE_SESSION_PREFS };
    }
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== "object") {
      return { ...DEFAULT_PROFILE_SESSION_PREFS };
    }
    const rec = parsed as Record<string, unknown>;
    return {
      lastActiveProfileId: isSafeProfileId(rec.lastActiveProfileId)
        ? rec.lastActiveProfileId
        : null,
      explicitlyLoggedOut: rec.explicitlyLoggedOut === true,
    };
  } catch {
    return { ...DEFAULT_PROFILE_SESSION_PREFS };
  }
}

export function writeProfileSessionPrefs(
  prefs: ProfileSessionPrefs,
  storage: KeyValueStorageLike | null = getDefaultStorage()
): void {
  if (!storage) {
    return;
  }
  const sanitized: ProfileSessionPrefs = {
    lastActiveProfileId: isSafeProfileId(prefs.lastActiveProfileId)
      ? prefs.lastActiveProfileId
      : null,
    explicitlyLoggedOut: prefs.explicitlyLoggedOut === true,
  };
  try {
    storage.setItem(PROFILE_SESSION_STORAGE_KEY, JSON.stringify(sanitized));
  } catch {
    // Non-fatal: app still works in-memory if localStorage is unavailable.
  }
}

export function recordActiveProfileLogin(
  profileId: number,
  storage: KeyValueStorageLike | null = getDefaultStorage()
): ProfileSessionPrefs {
  const next: ProfileSessionPrefs = {
    lastActiveProfileId: isSafeProfileId(profileId) ? profileId : null,
    explicitlyLoggedOut: false,
  };
  writeProfileSessionPrefs(next, storage);
  return next;
}

export function recordExplicitLogout(
  storage: KeyValueStorageLike | null = getDefaultStorage()
): ProfileSessionPrefs {
  const current = readProfileSessionPrefs(storage);
  const next: ProfileSessionPrefs = {
    lastActiveProfileId: current.lastActiveProfileId,
    explicitlyLoggedOut: true,
  };
  writeProfileSessionPrefs(next, storage);
  return next;
}

export function recordProfileForgotten(
  profileId: number,
  storage: KeyValueStorageLike | null = getDefaultStorage()
): ProfileSessionPrefs {
  const current = readProfileSessionPrefs(storage);
  const next: ProfileSessionPrefs = {
    lastActiveProfileId:
      current.lastActiveProfileId === profileId
        ? null
        : current.lastActiveProfileId,
    explicitlyLoggedOut: current.explicitlyLoggedOut,
  };
  writeProfileSessionPrefs(next, storage);
  return next;
}

function parseLastConnectedMs(profile: Profile): number {
  const raw = profile.lastConnected;
  if (typeof raw === "number" && Number.isFinite(raw)) {
    return raw;
  }
  if (typeof raw === "string" && raw.trim().length > 0) {
    const parsed = Date.parse(raw);
    if (Number.isFinite(parsed)) {
      return parsed;
    }
  }
  return 0;
}

export function sortProfilesByRecent(profiles: Profile[]): Profile[] {
  return [...profiles]
    .filter((p) => p && isSafeProfileId(p.id) && p.user)
    .sort((a, b) => {
      const diff = parseLastConnectedMs(b) - parseLastConnectedMs(a);
      if (diff !== 0) {
        return diff;
      }
      return b.id - a.id;
    });
}

/**
 * Selects which saved Butler profile should be auto-restored on cold start.
 * Returns null if the user explicitly signed out or no valid saved profiles exist.
 */
export function pickAutoRestoreProfile(
  profiles: Profile[],
  prefs: ProfileSessionPrefs
): Profile | null {
  if (prefs.explicitlyLoggedOut) {
    return null;
  }
  const sorted = sortProfilesByRecent(profiles);
  if (sorted.length === 0) {
    return null;
  }
  if (isSafeProfileId(prefs.lastActiveProfileId)) {
    const match = sorted.find((p) => p.id === prefs.lastActiveProfileId);
    if (match) {
      return match;
    }
  }
  return sorted[0];
}
