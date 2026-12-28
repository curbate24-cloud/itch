/**
 * Phase 3H pure session-lifecycle helpers shared across the web/Android shell.
 *
 * Manages:
 * - Auth epoch fencing so late post-logout RPC responses never repopulate Redux.
 * - Conservative detection of expired/invalidated Butler sessions.
 * - Deterministic Android hardware/gesture Back button priority.
 * - Safe foreground resume health check and download-refresh coordination.
 */

let currentAuthEpoch = 0;

export function getAuthEpoch(): number {
  return currentAuthEpoch;
}

export function advanceAuthEpoch(): number {
  currentAuthEpoch += 1;
  return currentAuthEpoch;
}

export function isEpochCurrent(epoch: number): boolean {
  return epoch === currentAuthEpoch;
}

export function resetAuthEpochForTests(): void {
  currentAuthEpoch = 0;
}

const SESSION_EXPIRED_PATTERNS = [
  /\binvalid\s+api\s+key\b/i,
  /\bnot\s+logged\s+in\b/i,
  /\bprofile\s+not\s+found\b/i,
  /\bunauthorized\b/i,
  /\bsession\s+expired\b/i,
  /\bhttp\s*401\b/i,
];

/**
 * Returns true when an error indicates the active itch.io / Butler session is
 * no longer authorized. Never echoes or retains tokens or credentials.
 */
export function isSessionExpiredError(err: unknown): boolean {
  if (!err || typeof err !== "object") {
    return false;
  }
  const maybe = err as { code?: unknown; rpcCode?: unknown; message?: unknown };
  if (maybe.code === "OAUTH_SESSION_EXPIRED") {
    return true;
  }
  if (maybe.rpcCode === 401) {
    return true;
  }
  const msg = typeof maybe.message === "string" ? maybe.message : "";
  if (!msg) {
    return false;
  }
  return SESSION_EXPIRED_PATTERNS.some((re) => re.test(msg));
}

export type BackAction =
  | "close_modal"
  | "close_menu"
  | "close_drawer"
  | "go_back"
  | "exit";

/**
 * Deterministic Android Back navigation priority:
 * 1. Close frontmost modal
 * 2. Close active context/user menu overlay
 * 3. Close mobile navigation drawer
 * 4. Navigate back inside current tab history
 * 5. Let Android perform default back/exit
 */
export function resolveBackAction(params: {
  hasModal: boolean;
  menuOpen?: boolean;
  drawerOpen: boolean;
  canGoBack: boolean;
}): BackAction {
  if (params.hasModal) {
    return "close_modal";
  }
  if (params.menuOpen) {
    return "close_menu";
  }
  if (params.drawerOpen) {
    return "close_drawer";
  }
  if (params.canGoBack) {
    return "go_back";
  }
  return "exit";
}

export interface ForegroundResumerDeps {
  healthCheck: () => Promise<{ ok: boolean }>;
  restartButler: () => Promise<unknown>;
  isAuthenticated: () => boolean;
  refreshDownloads: () => void;
  onButlerRecovered?: () => void;
  onError?: (err: unknown) => void;
}

/**
 * Coordinates quiet Butler health checks and download refreshes when the
 * Android app returns to the foreground. Prevents overlapping resume checks.
 */
export function createForegroundResumer(deps: ForegroundResumerDeps) {
  let inFlight = false;

  return async function handleForegroundResume(): Promise<
    "skipped" | "healthy" | "restarted" | "failed"
  > {
    if (inFlight) {
      return "skipped";
    }
    inFlight = true;
    try {
      let healthy = false;
      try {
        const res = await deps.healthCheck();
        healthy = Boolean(res?.ok);
      } catch {
        healthy = false;
      }

      if (healthy) {
        if (deps.isAuthenticated()) {
          deps.refreshDownloads();
        }
        return "healthy";
      }

      await deps.restartButler();
      if (deps.onButlerRecovered) {
        deps.onButlerRecovered();
      }
      if (deps.isAuthenticated()) {
        deps.refreshDownloads();
      }
      return "restarted";
    } catch (err) {
      if (deps.onError) {
        deps.onError(err);
      }
      return "failed";
    } finally {
      inFlight = false;
    }
  };
}
