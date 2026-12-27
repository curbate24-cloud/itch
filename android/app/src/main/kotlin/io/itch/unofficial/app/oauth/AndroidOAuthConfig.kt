package io.itch.unofficial.app.oauth

import io.itch.unofficial.app.BuildConfig

/**
 * Runtime OAuth configuration for the unofficial Android client (Phase 3G.5).
 *
 * IMPORTANT EXTERNAL DECISIONS:
 * - E1 (clientId): Reuses the existing upstream itch.io desktop client ID strictly as a
 *   development placeholder. Upstream approval for this unofficial Android app is NOT claimed.
 * - E2 (redirectUri): Uses the exact existing upstream desktop redirect URI
 *   (`itch://oauth-callback`, matching `src/main/reactors/login.ts`) after real-device testing
 *   rejected `io.itch.unofficial.oauth://callback` with "invalid redirect URI". End-to-end
 *   real-device login completion on Android is NOT claimed until verified on a device.
 * - Live OAuth gate: [LIVE_OAUTH_ENABLED] defaults to `false`. Debug builds can opt in
 *   explicitly via `-PenableLiveOAuthDebug=true`. Release builds unconditionally enforce `false`
 *   in both Gradle and [resolveLiveEnabled].
 */
object AndroidOAuthConfig {
    const val AUTHORIZATION_ENDPOINT = "https://itch.io/user/oauth"

    /** Development placeholder copied from upstream desktop client; NOT approved for Android. */
    const val DEV_CLIENT_ID = "85252daf268d27fbefac93e1ac462bfd"

    /** Exact upstream desktop redirect URI (`src/main/reactors/login.ts`); no fallback to old scheme. */
    const val REDIRECT_SCHEME = "itch"
    const val REDIRECT_HOST = "oauth-callback"
    const val REDIRECT_URI = "$REDIRECT_SCHEME://$REDIRECT_HOST"

    const val SCOPE = "itch"
    const val DEVICE_INFO = "itch-android"

    /**
     * Default live-authorization gate. Remains `false` for normal builds and tests.
     */
    const val LIVE_OAUTH_ENABLED = false

    /**
     * Defense-in-depth gate: live OAuth can only be enabled when BOTH the build is debug
     * AND the explicit Gradle opt-in flag is true. Non-debug/release builds always return `false`.
     */
    @JvmStatic
    fun resolveLiveEnabled(
        isDebugBuild: Boolean,
        optInFlag: Boolean,
    ): Boolean = isDebugBuild && optInFlag

    /**
     * Resolves runtime OAuth config from generated [BuildConfig] flags.
     */
    @JvmStatic
    fun forBuild(
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        optInFlag: Boolean = BuildConfig.ENABLE_LIVE_OAUTH,
    ): RuntimeOAuthConfig = defaultConfig(
        liveEnabled = resolveLiveEnabled(
            isDebugBuild = isDebugBuild,
            optInFlag = optInFlag,
        ),
    )

    @JvmStatic
    fun defaultConfig(
        liveEnabled: Boolean = LIVE_OAUTH_ENABLED,
    ): RuntimeOAuthConfig = RuntimeOAuthConfig(
        oauthConfig = OAuthConfig(
            authorizationEndpoint = AUTHORIZATION_ENDPOINT,
            clientId = DEV_CLIENT_ID,
            redirectUri = REDIRECT_URI,
            scope = SCOPE,
            sessionTtlMs = OAuthConfig.DEFAULT_SESSION_TTL_MS,
            exchangeTimeoutMs = OAuthConfig.DEFAULT_EXCHANGE_TIMEOUT_MS,
            maxCallbackUriLength = OAuthConfig.DEFAULT_MAX_CALLBACK_URI_LENGTH,
            deviceInfo = DEVICE_INFO,
        ),
        liveEnabled = liveEnabled,
    )
}

/**
 * Bundles validated [OAuthConfig] with the explicit [liveEnabled] runtime gate.
 */
data class RuntimeOAuthConfig(
    val oauthConfig: OAuthConfig,
    val liveEnabled: Boolean = false,
)

/**
 * Stable wire code emitted when `startOAuthLogin` is invoked while live OAuth is gated off.
 */
object OAuthRuntimeErrorCodes {
    const val LIVE_DISABLED = "OAUTH_LIVE_DISABLED"
}
