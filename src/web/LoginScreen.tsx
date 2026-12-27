import { actions } from "common/actions";
import React, { useCallback, useEffect, useRef, useState } from "react";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import Link from "renderer/basics/Link";
import LoadingCircle from "renderer/basics/LoadingCircle";
import { useAppDispatch } from "renderer/hooks/redux";
import Links from "renderer/scenes/GateScene/Links";
import styles from "renderer/scenes/GateScene/LoginForm/LoginForm.module.css";
import { T } from "renderer/t";
import { oauth } from "./bridge";
import { isAndroidNative, type OAuthStatus } from "./native-bridge";
import {
  DEFAULT_OAUTH_STATUS,
  deriveOAuthLoginView,
  toButlerProfile,
} from "./oauth-login-model";

interface Props {
  showLegacy: boolean;
  setShowLegacy: (showLegacy: boolean) => void;
}

/**
 * Android/web override for `renderer/scenes/GateScene/LoginScreen`.
 *
 * Scope (Phase 3G.2):
 * - Preserves the original itch.io GateScene / LoginForm styling and controls.
 * - OAuth PKCE only: intentionally excludes password, API-key, TOTP, CAPTCHA,
 *   manual code paste, and saved-profile (`Profile.List`) login on Android.
 * - Keeps the live sign-in button disabled whenever native `liveEnabled` is false.
 * - Receives only secret-free status snapshots from Kotlin; authorization codes,
 *   PKCE verifiers, `state`, authorization URLs, and cookies never enter JS.
 * - Upstream Electron `src/renderer/scenes/GateScene/LoginScreen.tsx` remains untouched.
 */
const AndroidLoginScreen = (_props: Props) => {
  const dispatch = useAppDispatch();
  const nativeAndroid = isAndroidNative();
  const [loading, setLoading] = useState(nativeAndroid);
  const [submitting, setSubmitting] = useState(false);
  const [status, setStatus] = useState<OAuthStatus>(DEFAULT_OAUTH_STATUS);
  const succeededSessionRef = useRef<string | null>(null);

  const applyStatus = useCallback(
    (next: OAuthStatus) => {
      setStatus(next);
      setLoading(false);
      if (next.phase === "SUCCEEDED" && next.profile) {
        const key = next.sessionId || `profile-${next.profile.id}`;
        if (succeededSessionRef.current !== key) {
          succeededSessionRef.current = key;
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
      const started = await oauth.startLogin();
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

  if (view.mode === "loading") {
    return <LoadingCircle wide />;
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
        {view.errorMessage ? (
          <div className={styles.error}>
            <div className={styles.header}>
              <Icon icon="error" />
              {view.errorMessage}
            </div>
          </div>
        ) : null}

        {view.mode === "pending" || view.mode === "exchanging" ? (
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
      ) : null}
    </>
  );
};

export default AndroidLoginScreen;
