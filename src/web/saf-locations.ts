import {
  saf,
  type SafDirectoryInfo,
  type SafReleaseResult,
  type SafSelectDirectoryResult,
  type SafValidationResult,
} from "./bridge";
import { isAndroidNative } from "./native-bridge";

const DEFAULT_SAF_STORAGE_KEY = "itch_android_default_saf_uri_v1";

export interface SafLocationEntry {
  uri: string;
  displayName: string;
  persistedAtMs?: number;
  canRead: boolean;
  canWrite: boolean;
  isDefault: boolean;
  valid: boolean;
  validationStatus: string;
  validationMessage: string | null;
}

export interface SafKeyValueStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

export interface SafLocationsDeps {
  isNativeAndroid: () => boolean;
  selectDirectory: () => Promise<SafSelectDirectoryResult>;
  getSelectedDirectories: () => Promise<SafDirectoryInfo[]>;
  validateDirectory: (uri: string) => Promise<SafValidationResult>;
  releaseDirectoryPermission: (uri: string) => Promise<SafReleaseResult>;
  storage: SafKeyValueStorage;
}

function createBrowserStorage(): SafKeyValueStorage {
  return {
    getItem(key: string): string | null {
      try {
        return typeof window !== "undefined" && window.localStorage
          ? window.localStorage.getItem(key)
          : null;
      } catch {
        return null;
      }
    },
    setItem(key: string, value: string): void {
      try {
        if (typeof window !== "undefined" && window.localStorage) {
          window.localStorage.setItem(key, value);
        }
      } catch {
        // Ignore storage quota/private mode errors honestly.
      }
    },
    removeItem(key: string): void {
      try {
        if (typeof window !== "undefined" && window.localStorage) {
          window.localStorage.removeItem(key);
        }
      } catch {
        // Ignore storage errors.
      }
    },
  };
}

export const defaultSafLocationsDeps: SafLocationsDeps = {
  isNativeAndroid: isAndroidNative,
  selectDirectory: () => saf.selectDirectory(),
  getSelectedDirectories: () => saf.getSelectedDirectories(),
  validateDirectory: (uri) => saf.validateDirectory(uri),
  releaseDirectoryPermission: (uri) => saf.releaseDirectoryPermission(uri),
  storage: createBrowserStorage(),
};

/**
 * Strictly requires Android SAF `content://` tree URIs.
 * Raw POSIX paths must never be stored as SAF export destinations.
 */
export function isValidSafContentUri(uri: string | null | undefined): boolean {
  if (!uri || typeof uri !== "string") {
    return false;
  }
  const trimmed = uri.trim();
  return /^content:\/\/[^/\s]+/i.test(trimmed);
}

export function getStoredDefaultSafUri(
  deps: Pick<SafLocationsDeps, "storage"> = defaultSafLocationsDeps
): string | null {
  const raw = deps.storage.getItem(DEFAULT_SAF_STORAGE_KEY);
  return isValidSafContentUri(raw) ? raw!.trim() : null;
}

function writeStoredDefaultSafUri(
  uri: string | null,
  deps: Pick<SafLocationsDeps, "storage">
): void {
  if (!uri) {
    deps.storage.removeItem(DEFAULT_SAF_STORAGE_KEY);
    return;
  }
  if (!isValidSafContentUri(uri)) {
    throw new Error(
      "Only Android Storage Access Framework content:// URIs may be saved as SAF export folders."
    );
  }
  deps.storage.setItem(DEFAULT_SAF_STORAGE_KEY, uri.trim());
}

export async function listSafLocations(
  deps: SafLocationsDeps = defaultSafLocationsDeps
): Promise<SafLocationEntry[]> {
  if (!deps.isNativeAndroid()) {
    return [];
  }
  const dirs = await deps.getSelectedDirectories();
  const storedDefault = getStoredDefaultSafUri(deps);
  const results: SafLocationEntry[] = [];

  for (const dir of dirs) {
    if (!isValidSafContentUri(dir?.uri)) {
      continue;
    }
    let valid = false;
    let validationStatus = "unknown";
    let validationMessage: string | null = null;
    try {
      const check = await deps.validateDirectory(dir.uri);
      valid = Boolean(check?.valid);
      validationStatus = check?.status || (valid ? "valid" : "invalid");
      validationMessage = check?.errorMessage ?? null;
    } catch (err: any) {
      valid = false;
      validationStatus = "error";
      validationMessage =
        err?.message || "Could not verify folder access permission.";
    }

    results.push({
      uri: dir.uri,
      displayName: dir.displayName || dir.uri,
      persistedAtMs: dir.persistedAtMs,
      canRead: Boolean(dir.canRead),
      canWrite: Boolean(dir.canWrite),
      isDefault: storedDefault === dir.uri,
      valid,
      validationStatus,
      validationMessage,
    });
  }

  return results;
}

export type AddSafLocationResult =
  | { status: "selected"; directory: SafLocationEntry }
  | { status: "cancelled" }
  | { status: "error"; message: string; code?: string };

export async function addSafLocation(
  deps: SafLocationsDeps = defaultSafLocationsDeps
): Promise<AddSafLocationResult> {
  if (!deps.isNativeAndroid()) {
    return {
      status: "error",
      code: "UNSUPPORTED_ON_PLATFORM",
      message:
        "Android Storage Access Framework folder selection is only available in the Android app.",
    };
  }

  try {
    const pick = await deps.selectDirectory();
    if (pick.status === "cancelled") {
      return { status: "cancelled" };
    }
    if (pick.status !== "selected" || !pick.directory?.uri) {
      return {
        status: "error",
        code: pick.status,
        message: pick.message || "Could not select the folder.",
      };
    }

    const uri = pick.directory.uri.trim();
    if (!isValidSafContentUri(uri)) {
      return {
        status: "error",
        code: "INVALID_URI",
        message:
          "Selected folder did not return a valid Android content:// URI.",
      };
    }

    const validation = await deps.validateDirectory(uri);
    const currentDefault = getStoredDefaultSafUri(deps);
    let isDefault = currentDefault === uri;
    if (!currentDefault && validation.valid) {
      writeStoredDefaultSafUri(uri, deps);
      isDefault = true;
    }

    return {
      status: "selected",
      directory: {
        uri,
        displayName: pick.directory.displayName || uri,
        persistedAtMs: pick.directory.persistedAtMs,
        canRead: Boolean(pick.directory.canRead),
        canWrite: Boolean(pick.directory.canWrite),
        isDefault,
        valid: Boolean(validation.valid),
        validationStatus: validation.status,
        validationMessage: validation.errorMessage ?? null,
      },
    };
  } catch (err: any) {
    return {
      status: "error",
      code: err?.code,
      message: err?.message || "Failed to open Android folder picker.",
    };
  }
}

export async function setDefaultSafLocation(
  uri: string,
  deps: SafLocationsDeps = defaultSafLocationsDeps
): Promise<{ ok: boolean; message?: string }> {
  if (!isValidSafContentUri(uri)) {
    return {
      ok: false,
      message: "Invalid SAF folder URI (expected content://).",
    };
  }
  if (!deps.isNativeAndroid()) {
    return {
      ok: false,
      message: "SAF folder selection is only available on Android.",
    };
  }
  const validation = await deps.validateDirectory(uri);
  if (!validation.valid) {
    return {
      ok: false,
      message:
        validation.errorMessage ||
        "Permission for this folder is no longer valid. Please select it again.",
    };
  }
  writeStoredDefaultSafUri(uri, deps);
  return { ok: true };
}

export async function removeSafLocation(
  uri: string,
  deps: SafLocationsDeps = defaultSafLocationsDeps
): Promise<{ ok: boolean; released: boolean; message?: string }> {
  if (!isValidSafContentUri(uri)) {
    return {
      ok: false,
      released: false,
      message: "Invalid SAF folder URI (expected content://).",
    };
  }
  if (!deps.isNativeAndroid()) {
    return {
      ok: false,
      released: false,
      message: "SAF permission management is only available on Android.",
    };
  }
  const result = await deps.releaseDirectoryPermission(uri);
  if (getStoredDefaultSafUri(deps) === uri) {
    writeStoredDefaultSafUri(null, deps);
  }
  return {
    ok: result.released || !result.hadPermission,
    released: result.released,
    message: result.errorMessage ?? undefined,
  };
}

export async function getDefaultSafLocation(
  deps: SafLocationsDeps = defaultSafLocationsDeps
): Promise<SafLocationEntry | null> {
  const defaultUri = getStoredDefaultSafUri(deps);
  if (!defaultUri || !deps.isNativeAndroid()) {
    return null;
  }
  const entries = await listSafLocations(deps);
  return entries.find((entry) => entry.uri === defaultUri && entry.valid) ?? null;
}
