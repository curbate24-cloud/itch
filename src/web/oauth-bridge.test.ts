import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { oauth } from "./bridge";
import {
  deserializeNativeError,
  NativeBridgeError,
  UnsupportedInBrowserError,
} from "./errors";
import {
  createOAuthBridge,
  sanitizeOAuthStartResponse,
  sanitizeOAuthStatus,
  type OAuthStatus,
} from "./native-bridge";
import {
  DEFAULT_OAUTH_STATUS,
  deriveOAuthLoginView,
  isOAuthInProgress,
  OAUTH_BROWSER_UNAVAILABLE_MESSAGE,
  OAUTH_LIVE_DISABLED_MESSAGE,
  toButlerProfile,
} from "./oauth-login-model";

const sampleOAuthStatus: OAuthStatus = {
  phase: "SUCCEEDED",
  sessionId: "sess-123",
  expiresAtMs: null,
  profile: {
    id: 42,
    lastConnected: "2026-12-27T08:00:00Z",
    user: {
      id: 42,
      username: "indie_dev",
      displayName: "Indie Dev",
      developer: true,
      pressUser: false,
      url: "https://indie-dev.itch.io",
      coverUrl: "https://img.itch.zone/avatar.png",
      stillCoverUrl: "",
    },
  },
  errorCode: null,
  errorMessage: null,
  retryAllowed: true,
  liveEnabled: true,
};

describe("OAuth bridge browser fallback", () => {
  it("rejects all OAuth bridge methods with UnsupportedInBrowserError outside Android", async () => {
    await assert.rejects(
      () => oauth.startLogin(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.capability, "oauth.startLogin");
        return true;
      }
    );
    await assert.rejects(
      () => oauth.cancelLogin(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.capability, "oauth.cancelLogin");
        return true;
      }
    );
    await assert.rejects(
      () => oauth.resetSession(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.capability, "oauth.resetSession");
        return true;
      }
    );
    await assert.rejects(
      () => oauth.getStatus(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.capability, "oauth.getStatus");
        return true;
      }
    );
    await assert.rejects(
      () => oauth.addStateListener(() => {}),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.capability, "oauth.stateListener");
        return true;
      }
    );
  });

  it("does not expose raw callback submission to JavaScript", () => {
    assert.equal("submitOAuthCallback" in oauth, false);
    const bridge = createOAuthBridge({});
    assert.equal("submitOAuthCallback" in bridge, false);
  });
});

describe("OAuth error deserialization", () => {
  const oauthCodes = [
    "OAUTH_LIVE_DISABLED",
    "OAUTH_INVALID_CONFIG",
    "OAUTH_ALREADY_IN_PROGRESS",
    "OAUTH_NO_PENDING_SESSION",
    "OAUTH_SESSION_EXPIRED",
    "OAUTH_CANCELLED",
    "OAUTH_PROVIDER_ERROR",
    "OAUTH_INVALID_CALLBACK",
    "OAUTH_STATE_MISMATCH",
    "OAUTH_MISSING_CODE",
    "OAUTH_MISSING_STATE",
    "OAUTH_STORAGE_ERROR",
    "OAUTH_INVALID_RESPONSE",
    "OAUTH_BROWSER_LAUNCH_FAILED",
  ] as const;

  for (const code of oauthCodes) {
    it(`preserves ${code}`, () => {
      const err = deserializeNativeError(
        {
          code,
          data: {
            code,
            capability: "oauth.startLogin",
            message: `Error ${code}`,
          },
        },
        "oauth.startLogin"
      );
      assert.ok(err instanceof NativeBridgeError);
      assert.equal(err.code, code);
      assert.equal(err.capability, "oauth.startLogin");
    });
  }
});

describe("OAuth bridge sanitization and forwarding", () => {
  it("strips any unexpected secrets from status and start responses", () => {
    const dirtyStatus = {
      ...sampleOAuthStatus,
      code: "SECRET_CODE",
      codeVerifier: "SECRET_VERIFIER",
      state: "SECRET_STATE",
      authorizationUrl: "https://itch.io/user/oauth?secret=1",
      cookie: { itchio_token: "SECRET_COOKIE" },
      profile: {
        ...sampleOAuthStatus.profile!,
        cookie: "SECRET_PROFILE_COOKIE",
        user: {
          ...sampleOAuthStatus.profile!.user,
          stillCoverUrl: "javascript:alert(1)",
        },
      },
    };
    const clean = sanitizeOAuthStatus(dirtyStatus);
    const serialized = JSON.stringify(clean);
    assert.equal(serialized.includes("SECRET_CODE"), false);
    assert.equal(serialized.includes("SECRET_VERIFIER"), false);
    assert.equal(serialized.includes("SECRET_STATE"), false);
    assert.equal(serialized.includes("SECRET_COOKIE"), false);
    assert.equal(serialized.includes("authorizationUrl"), false);
    assert.equal(clean.profile?.user.stillCoverUrl, "");

    const cleanStart = sanitizeOAuthStartResponse({
      phase: "PENDING",
      sessionId: "sess-1",
      expiresAtMs: 123456,
      liveEnabled: true,
      authorizationUrl: "https://itch.io/user/oauth?state=secret",
      codeVerifier: "secret",
    });
    assert.deepEqual(cleanStart, {
      phase: "PENDING",
      sessionId: "sess-1",
      expiresAtMs: 123456,
      liveEnabled: true,
    });
  });

  it("rejects malformed start responses and missing plugin methods", async () => {
    assert.throws(
      () => sanitizeOAuthStartResponse({ phase: "PENDING" }),
      (err: unknown) =>
        err instanceof NativeBridgeError &&
        err.code === "OAUTH_INVALID_RESPONSE"
    );

    const empty = createOAuthBridge({});
    await assert.rejects(
      () => empty.startLogin(),
      (err: unknown) =>
        err instanceof NativeBridgeError && err.code === "NOT_IMPLEMENTED"
    );
    await assert.rejects(
      () => empty.getStatus(),
      (err: unknown) =>
        err instanceof NativeBridgeError && err.code === "NOT_IMPLEMENTED"
    );
  });

  it("forwards options and sanitizes state listener payloads", async () => {
    let capturedStart: unknown = null;
    let capturedCancel: unknown = null;
    let listenerFn: ((status: OAuthStatus) => void) | null = null;

    const bridge = createOAuthBridge({
      startOAuthLogin: async (options) => {
        capturedStart = options;
        return {
          phase: "PENDING",
          sessionId: "sess-2",
          expiresAtMs: 99999,
          liveEnabled: true,
        };
      },
      cancelOAuthLogin: async (options) => {
        capturedCancel = options;
        return {
          ...DEFAULT_OAUTH_STATUS,
          phase: "CANCELLED",
          liveEnabled: true,
        };
      },
      resetOAuthSession: async () =>
        ({
          ...DEFAULT_OAUTH_STATUS,
          phase: "IDLE",
          liveEnabled: true,
          cookie: "MUST_BE_STRIPPED",
        } as unknown as OAuthStatus),
      getOAuthStatus: async () => DEFAULT_OAUTH_STATUS,
      addListener: async (_event, fn) => {
        listenerFn = fn;
        return { remove: async () => {} };
      },
    });

    await bridge.startLogin({ forceReplace: true });
    assert.deepEqual(capturedStart, { forceReplace: true });

    await bridge.cancelLogin({ sessionId: "  sess-2  " });
    assert.deepEqual(capturedCancel, { sessionId: "sess-2" });

    const resetStatus = await bridge.resetSession();
    assert.equal(resetStatus.phase, "IDLE");
    assert.equal(resetStatus.profile, null);
    assert.equal(JSON.stringify(resetStatus).includes("MUST_BE_STRIPPED"), false);

    const observed: OAuthStatus[] = [];
    await bridge.addStateListener((s) => observed.push(s));
    assert.ok(listenerFn);
    (listenerFn as (raw: unknown) => void)({
      ...sampleOAuthStatus,
      code: "SHOULD_BE_STRIPPED",
    });
    assert.equal(observed.length, 1);
    assert.equal(JSON.stringify(observed[0]).includes("SHOULD_BE_STRIPPED"), false);
  });
});

describe("Android OAuth login view model", () => {
  it("reports honest browser-unavailable and live-disabled states", () => {
    const browserView = deriveOAuthLoginView({
      isNativeAndroid: false,
      loading: false,
      status: DEFAULT_OAUTH_STATUS,
      submitting: false,
    });
    assert.equal(browserView.mode, "browser_unavailable");
    assert.equal(browserView.canStart, false);
    assert.equal(browserView.statusMessage, OAUTH_BROWSER_UNAVAILABLE_MESSAGE);

    const disabledView = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: { ...DEFAULT_OAUTH_STATUS, liveEnabled: false },
      submitting: false,
    });
    assert.equal(disabledView.mode, "live_disabled");
    assert.equal(disabledView.canStart, false);
    assert.equal(disabledView.canCancel, false);
    assert.equal(disabledView.statusMessage, OAUTH_LIVE_DISABLED_MESSAGE);
  });

  it("handles ready, pending, exchanging, cancelled, failed, expired, and succeeded states", () => {
    const ready = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: { ...DEFAULT_OAUTH_STATUS, liveEnabled: true },
      submitting: false,
    });
    assert.equal(ready.mode, "ready");
    assert.equal(ready.canStart, true);

    const pending = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: { ...DEFAULT_OAUTH_STATUS, phase: "PENDING", liveEnabled: true },
      submitting: false,
    });
    assert.equal(pending.mode, "pending");
    assert.equal(pending.canCancel, true);
    assert.equal(isOAuthInProgress("PENDING"), true);

    const exchanging = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: {
        ...DEFAULT_OAUTH_STATUS,
        phase: "EXCHANGING",
        liveEnabled: true,
      },
      submitting: false,
    });
    assert.equal(exchanging.mode, "exchanging");
    assert.equal(exchanging.canCancel, true);
    assert.equal(isOAuthInProgress("EXCHANGING"), true);

    const cancelled = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: {
        ...DEFAULT_OAUTH_STATUS,
        phase: "CANCELLED",
        liveEnabled: true,
      },
      submitting: false,
    });
    assert.equal(cancelled.mode, "cancelled");
    assert.equal(cancelled.canStart, true);
    assert.equal(cancelled.showRetry, true);

    const failed = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: {
        ...DEFAULT_OAUTH_STATUS,
        phase: "FAILED",
        errorMessage: "Exchange timed out.",
        liveEnabled: true,
      },
      submitting: false,
    });
    assert.equal(failed.mode, "failed");
    assert.equal(failed.canStart, true);
    assert.equal(failed.errorMessage, "Exchange timed out.");

    const expired = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: {
        ...DEFAULT_OAUTH_STATUS,
        phase: "EXPIRED",
        liveEnabled: true,
      },
      submitting: false,
    });
    assert.equal(expired.mode, "expired");
    assert.equal(expired.canStart, true);

    const succeeded = deriveOAuthLoginView({
      isNativeAndroid: true,
      loading: false,
      status: sampleOAuthStatus,
      submitting: false,
    });
    assert.equal(succeeded.mode, "succeeded");
    assert.equal(isOAuthInProgress("SUCCEEDED"), false);

    const butlerProfile = toButlerProfile(sampleOAuthStatus.profile!);
    assert.equal(butlerProfile.id, 42);
    assert.equal(butlerProfile.user.username, "indie_dev");
  });
});
