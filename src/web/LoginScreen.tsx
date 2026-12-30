import { actions } from "common/actions";
import type { Profile } from "common/butlerd/messages";
import React, { useCallback, useEffect, useRef, useState } from "react";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import Link from "renderer/basics/Link";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useWatcher } from "renderer/hooks/useWatcher";
import Links from "renderer/scenes/GateScene/Links";
import styles from "renderer/scenes/GateScene/LoginForm/LoginForm.module.css";
import RememberedProfiles from "renderer/scenes/GateScene/RememberedProfiles";
import { T } from "renderer/t";
import { oauth } from "./bridge";
import {
  androidBridge,
  isAndroidNative,
  type OAuthStatus,
} from "./native-bridge";
import {
  DEFAULT_OAUTH_STATUS,
  deriveOAuthLoginView,
  toButlerProfile,
} from "./oauth-login-model";
import {
  readProfileSessionPrefs,
  sortProfilesByRecent,
} from "./profile-session";

interface Props {
  showLegacy: boolean;
  setShowLegacy: (showLegacy: boolean) => void;
}

/**
 * Android/web override for `renderer/scenes/GateScene/LoginScreen`.
 *
 * Preserves the original itch.io GateScene / RememberedProfiles / LoginForm UI:
 * - Loads real saved profiles from Butler via `Profile.List` (zero fake accounts).
 * - Displays upstream `RememberedProfiles` so users can switch accounts, restore
 *   saved sessions, or forget individual profiles (`Profile.Forget`).
 * - Allows adding a new account via OAuth PKCE (`forceReplace: true`) without
 *   deleting existing saved profiles from Butler.
 * - Never exposes passwords, tokens, PKCE verifiers, or cookies to JS.
 * - Upstream Electron `src/renderer/scenes/GateScene/LoginScreen.tsx` remains untouched.
 */
const AndroidLoginScreen = (_props: Props) => {
  const dispatch = useAppDispatch();
  const nativeAndroid = isAndroidNative();
  const setupDone = useAppSelector((rs) => rs.setup.done);
  const loginError = useAppSelector((rs) => rs.profile.login.error);
  const blockingOperation = useAppSelector(
    (rs) => rs.profile.login.blockingOperation
  );

  const [loading, setLoading] = useState(nativeAndroid);
  const [profilesLoading, setProfilesLoading] = useState(nativeAndroid);
  const [profiles, setProfiles] = useState<Profile[]>([]);
  const [showForm, setShowForm] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [status, setStatus] = useState<OAuthStatus>(DEFAULT_OAUTH_STATUS);
  const succeededSessionRef = useRef<string | null>(null);
  const oauthInitiatedByUserRef = useRef(false);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const loadProfiles = useCallback(async () => {
    if (!nativeAndroid || !setupDone) {
      if (mountedRef.current) {
        setProfilesLoading(false);
      }
      return;
    }
    try {
      const res = await androidBridge.butlerdCall<{ profiles?: Profile[] }>(
        "Profile.List",
        {}
      );
      if (!mountedRef.current) {
        return;
      }
      const list = sortProfilesByRecent(res?.profiles ?? []);
      setProfiles(list);
      if (list.length === 0) {
        setShowForm(true);
      }
    } catch {
      if (mountedRef.current) {
        setProfiles([]);
      }
    } finally {
      if (mountedRef.current) {
        setProfilesLoading(false);
      }
    }
  }, [nativeAndroid, setupDone]);

  useEffect(() => {
    void loadProfiles();
  }, [loadProfiles]);

  useWatcher((watcher) => {
    watcher.on(actions.profilesUpdated, async () => {
      await loadProfiles();
    });
  });

  const applyStatus = useCallback(
    (next: OAuthStatus) => {
      setStatus(next);
      setLoading(false);
      if (next.phase === "SUCCEEDED" && next.profile) {
        const prefs = readProfileSessionPrefs();
        if (prefs.explicitlyLoggedOut && !oauthInitiatedByUserRef.current) {
          return;
        }
        const key = next.sessionId || `profile-${next.profile.id}`;
        if (succeededSessionRef.current !== key) {
          succeededSessionRef.current = key;
          oauthInitiatedByUserRef.current = false;
          dispatch(
            actions.loginSucceeded({
              profile: toButlerProfile(next.profile),
            })
          );
        }
      }
    },
    [dispatch]
  );

  useEffect(() => {
    if (!nativeAndroid) {
      setLoading(false);
      return;
    }

    let cancelled = false;
    let removeListener: (() => Promise<void>) | null = null;

    oauth
      .addStateListener((next) => {
        if (!cancelled) {
          applyStatus(next);
        }
      })
      .then((handle) => {
        if (cancelled) {
          handle.remove().catch(() => {});
        } else {
          removeListener = () => handle.remove();
        }
      })
      .catch(() => {
        // Initial getStatus() below surfaces any bridge error honestly.
      });

    oauth
      .getStatus()
      .then((initial) => {
        if (!cancelled) {
          applyStatus(initial);
        }
      })
      .catch((err: unknown) => {
        if (!cancelled) {
          const message =
            err instanceof Error
              ? err.message
              : "Could not read native sign-in status.";
          setStatus({
            ...DEFAULT_OAUTH_STATUS,
            phase: "FAILED",
            errorMessage: message,
          });
          setLoading(false);
        }
      });

    return () => {
      cancelled = true;
      if (removeListener) {
        removeListener().catch(() => {});
      }
    };
  }, [nativeAndroid, applyStatus]);

  const initiate = useCallback(async () => {
    if (!nativeAndroid || !status.liveEnabled || submitting) {
      return;
    }
    setSubmitting(true);
    try {
      const started = await oauth.startLogin({ forceReplace: true });
      succeededSessionRef.current = null;
      oauthInitiatedByUserRef.current = true;
      setStatus((prev) => ({
        ...prev,
        phase: started.phase,
        sessionId: started.sessionId,
        expiresAtMs: started.expiresAtMs,
        errorCode: null,
        errorMessage: null,
        liveEnabled: started.liveEnabled,
      }));
    } catch (err: unknown) {
      const code =
        typeof (err as { code?: unknown })?.code === "string"
          ? ((err as { code: string }).code as string)
          : null;
      const message =
        err instanceof Error ? err.message : "Could not start sign-in.";
      setStatus((prev) => ({
        ...prev,
        phase: "FAILED",
        errorCode: code,
        errorMessage: message,
        retryAllowed: code !== "OAUTH_LIVE_DISABLED",
        liveEnabled:
          code === "OAUTH_LIVE_DISABLED" ? false : prev.liveEnabled,
      }));
    } finally {
      setSubmitting(false);
    }
  }, [nativeAndroid, status.liveEnabled, submitting]);

  const cancel = useCallback(async () => {
    if (!nativeAndroid) {
      return;
    }
    setSubmitting(true);
    try {
      const cancelledStatus = await oauth.cancelLogin(
        status.sessionId ? { sessionId: status.sessionId } : undefined
      );
      applyStatus(cancelledStatus);
    } catch (err: unknown) {
      const message =
        err instanceof Error ? err.message : "Could not cancel sign-in.";
      setStatus((prev) => ({
        ...prev,
        phase: "FAILED",
        errorMessage: message,
        retryAllowed: prev.liveEnabled,
      }));
    } finally {
      setSubmitting(false);
    }
  }, [nativeAndroid, status.sessionId, applyStatus]);

  const view = deriveOAuthLoginView({
    isNativeAndroid: nativeAndroid,
    loading,
    status,
    submitting,
  });

  if (view.mode === "loading" || profilesLoading || blockingOperation) {
    return <LoadingCircle wide />;
  }

  const savedLoginErrorMessage =
    loginError && typeof loginError.message === "string"
      ? loginError.message
      : null;

  const oauthFlowActive =
    view.mode === "pending" || view.mode === "exchanging";

  if (!showForm && !oauthFlowActive && profiles.length > 0) {
    return (
      <>
        {savedLoginErrorMessage ? (
          <div className={styles.error}>
            <div className={styles.header}>
              <Icon icon="error" />
              {savedLoginErrorMessage}
            </div>
          </div>
        ) : null}
        <RememberedProfiles
          profiles={profiles}
          showForm={() => setShowForm(true)}
        />
      </>
    );
  }

  return (
    <>
      <form
        className={styles.form}
        onSubmit={(e) => {
          e.preventDefault();
          initiate();
        }}
      >
        {view.errorMessage || savedLoginErrorMessage ? (
          <div className={styles.error}>
            <div className={styles.header}>
              <Icon icon="error" />
              {view.errorMessage || savedLoginErrorMessage}
            </div>
          </div>
        ) : null}

        {oauthFlowActive ? (
          <div className={styles.manualCodeSection}>
            <LoadingCircle wide />
            {view.statusMessage ? <p>{view.statusMessage}</p> : null}
          </div>
        ) : (
          <>
            <Button
              id="oauth-login-button"
              className={styles.loginButton}
              type="button"
              onClick={initiate}
              disabled={!view.canStart}
              fat
              primary
              label={T(["login.action.login_with_itchio"])}
              icon="itchio"
            />
            {view.statusMessage ? (
              <div className={styles.manualCodeSection}>
                <p className={styles.hint}>{view.statusMessage}</p>
              </div>
            ) : null}
          </>
        )}
      </form>

      {view.canCancel ? (
        <Links>
          <Link label={T(["prompt.action.cancel"])} onClick={cancel} />
        </Links>
      ) : profiles.length > 0 ? (
        <Links>
          <Link
            label={T(["login.action.show_remembered"])}
            onClick={() => setShowForm(false)}
          />
        </Links>
      ) : null}
    </>
  );
};

export default AndroidLoginScreen;
