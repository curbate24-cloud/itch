import type { Profile } from "common/butlerd/messages";
import type { OAuthPhase, OAuthProfile, OAuthStatus } from "./native-bridge";

export type OAuthLoginUiMode =
  | "loading"
  | "browser_unavailable"
  | "live_disabled"
  | "ready"
  | "pending"
  | "exchanging"
  | "failed"
  | "cancelled"
  | "expired"
  | "succeeded";

export interface OAuthLoginViewModel {
  mode: OAuthLoginUiMode;
  canStart: boolean;
  canCancel: boolean;
  showRetry: boolean;
  errorMessage: string | null;
  statusMessage: string | null;
}

export const DEFAULT_OAUTH_STATUS: OAuthStatus = {
  phase: "IDLE",
  sessionId: null,
  expiresAtMs: null,
  profile: null,
  errorCode: null,
  errorMessage: null,
  retryAllowed: true,
  liveEnabled: false,
};

export const OAUTH_LIVE_DISABLED_MESSAGE =
  "Sign-in is currently disabled pending client ID and Android redirect URI confirmation.";

export const OAUTH_BROWSER_UNAVAILABLE_MESSAGE =
  "Native Android sign-in is unavailable in the standalone browser preview.";

export function isOAuthInProgress(phase: OAuthPhase): boolean {
  return (
    phase === "PENDING" ||
    phase === "CALLBACK_RECEIVED" ||
    phase === "VALIDATING" ||
    phase === "EXCHANGING"
  );
}

/**
 * Converts a secret-free native [OAuthProfile] into the upstream `butlerd` [Profile]
 * shape expected by `actions.loginSucceeded({ profile })`.
 */
export function toButlerProfile(oauthProfile: OAuthProfile): Profile {
  return {
    id: oauthProfile.id,
    lastConnected: oauthProfile.lastConnected,
    user: {
      id: oauthProfile.user.id,
      username: oauthProfile.user.username,
      displayName: oauthProfile.user.displayName,
      developer: oauthProfile.user.developer,
      pressUser: oauthProfile.user.pressUser,
      url: oauthProfile.user.url,
      coverUrl: oauthProfile.user.coverUrl,
      stillCoverUrl: oauthProfile.user.stillCoverUrl,
    },
  };
}

/**
 * Pure UI state derivation for the Android OAuth-only login screen.
 * Exported for deterministic unit testing without DOM or CSS module dependencies.
 */
export function deriveOAuthLoginView(params: {
  isNativeAndroid: boolean;
  loading: boolean;
  status: OAuthStatus;
  submitting: boolean;
}): OAuthLoginViewModel {
  const { isNativeAndroid, loading, status, submitting } = params;

  if (!isNativeAndroid) {
    return {
      mode: "browser_unavailable",
      canStart: false,
      canCancel: false,
      showRetry: false,
      errorMessage: null,
      statusMessage: OAUTH_BROWSER_UNAVAILABLE_MESSAGE,
    };
  }

  if (loading) {
    return {
      mode: "loading",
      canStart: false,
      canCancel: false,
      showRetry: false,
      errorMessage: null,
      statusMessage: null,
    };
  }

  if (
    status.phase === "CALLBACK_RECEIVED" ||
    status.phase === "VALIDATING" ||
    status.phase === "EXCHANGING"
  ) {
    return {
      mode: "exchanging",
      canStart: false,
      canCancel: true,
      showRetry: false,
      errorMessage: null,
      statusMessage: "Completing sign-in with itch.io...",
    };
  }

  if (status.phase === "PENDING") {
    return {
      mode: "pending",
      canStart: false,
      canCancel: true,
      showRetry: false,
      errorMessage: null,
      statusMessage:
        "Complete sign-in in your browser, then return to this app.",
    };
  }

  if (status.phase === "SUCCEEDED" && status.profile) {
    return {
      mode: "succeeded",
      canStart: false,
      canCancel: false,
      showRetry: false,
      errorMessage: null,
      statusMessage: null,
    };
  }

  if (!status.liveEnabled) {
    return {
      mode: "live_disabled",
      canStart: false,
      canCancel: false,
      showRetry: false,
      errorMessage:
        status.phase === "FAILED" && status.errorMessage
          ? status.errorMessage
          : null,
      statusMessage: OAUTH_LIVE_DISABLED_MESSAGE,
    };
  }

  if (status.phase === "CANCELLED") {
    return {
      mode: "cancelled",
      canStart: !submitting && status.retryAllowed,
      canCancel: false,
      showRetry: true,
      errorMessage: null,
      statusMessage: "Sign-in was cancelled.",
    };
  }

  if (status.phase === "EXPIRED") {
    return {
      mode: "expired",
      canStart: !submitting && status.retryAllowed,
      canCancel: false,
      showRetry: true,
      errorMessage:
        status.errorMessage || "Sign-in session expired. Please try again.",
      statusMessage: null,
    };
  }

  if (status.phase === "FAILED") {
    return {
      mode: "failed",
      canStart: !submitting && status.retryAllowed,
      canCancel: false,
      showRetry: true,
      errorMessage:
        status.errorMessage || "Sign-in failed. Please try again.",
      statusMessage: null,
    };
  }

  return {
    mode: "ready",
    canStart: !submitting,
    canCancel: false,
    showRetry: false,
    errorMessage: null,
    statusMessage: null,
  };
}
