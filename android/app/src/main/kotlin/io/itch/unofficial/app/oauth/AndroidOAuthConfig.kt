package io.itch.unofficial.app.oauth

import io.itch.unofficial.app.BuildConfig

/**
 * Runtime OAuth configuration for the unofficial Android client (Phase 3G.4).
 *
 * IMPORTANT EXTERNAL DECISIONS:
 * - E1 (clientId): Reuses the existing upstream itch.io desktop client ID strictly as a
 *   development placeholder. Upstream approval for this unofficial Android app is NOT claimed.
 * - E2 (redirectUri): Uses an app-specific custom scheme (`io.itch.unofficial.oauth://callback`)
 *   to avoid colliding with the shared desktop `itch://` scheme. itch.io server-side acceptance
 *   of this redirect URI has NOT been confirmed until a real login succeeds.
 * - Live OAuth gate: [LIVE_OAUTH_ENABLED] defaults to `false`. Debug builds can opt in
 *   explicitly via `-PenableLiveOAuthDebug=true`. Release builds unconditionally enforce `false`
 *   in both Gradle and [resolveLiveEnabled].
 */
object AndroidOAuthConfig {
    const val AUTHORIZATION_ENDPOINT = "https://itch.io/user/oauth"

    /** Development placeholder copied from upstream desktop client; NOT approved for Android. */
    const val DEV_CLIENT_ID = "85252daf268d27fbefac93e1ac462bfd"

    /** App-specific Android scheme; NOT confirmed accepted by itch.io. */
    const val REDIRECT_SCHEME = "io.itch.unofficial.oauth"
    const val REDIRECT_HOST = "callback"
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
