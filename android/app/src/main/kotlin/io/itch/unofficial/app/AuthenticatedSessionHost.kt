package io.itch.unofficial.app

import android.content.Context
import io.itch.unofficial.app.downloads.AndroidDownloadManager
import io.itch.unofficial.app.oauth.AndroidOAuthConfig
import io.itch.unofficial.app.oauth.ButlerOAuthRpcExchanger
import io.itch.unofficial.app.oauth.OAuthCallbackRouter
import io.itch.unofficial.app.oauth.OAuthEncryptedStore
import io.itch.unofficial.app.oauth.OAuthSessionManager
import io.itch.unofficial.app.oauth.OAuthStatusSnapshot
import io.itch.unofficial.app.oauth.RuntimeOAuthConfig
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-scoped holder for authenticated session state, OAuth router, and Android download
 * manager so that Android configuration changes (e.g., screen rotation) preserve:
 * - the in-memory authenticated [OAuthSessionManager] profile snapshot,
 * - the running [ButlerProcessManager] daemon,
 * - active [AndroidDownloadManager] transfers.
 *
 * Cold process restart still starts unauthenticated because E4 restricts Android login to
 * OAuth PKCE only (no silent `Profile.UseSavedLogin` or stored credential shortcuts).
 */
class AuthenticatedSessionHost private constructor(
    val butlerManager: ButlerProcessManager,
    val safManager: SafDirectoryManager,
    val safFileOps: SafFileOperations,
    val runtimeOAuthConfig: RuntimeOAuthConfig,
    val oauthCallbackRouter: OAuthCallbackRouter,
    val oauthExchanger: ButlerOAuthRpcExchanger,
    val oauthSessionManager: OAuthSessionManager,
    val downloadManager: AndroidDownloadManager,
) {
    private val authEpoch = AtomicLong(1L)
    private val downloadListeners = CopyOnWriteArraySet<AndroidDownloadManager.EventSink>()

    fun currentAuthEpoch(): Long = authEpoch.get()

    fun addDownloadListener(listener: AndroidDownloadManager.EventSink) {
        downloadListeners.add(listener)
    }

    fun removeDownloadListener(listener: AndroidDownloadManager.EventSink) {
        downloadListeners.remove(listener)
    }

    /**
     * Atomically invalidates all authenticated in-flight operations on logout:
     * 1. Advances [authEpoch] so late RPC results are recognizable as stale.
     * 2. Cancels active OAuth code exchange and all in-flight Butler RPCs (keeps daemon alive).
     * 3. Cancels active Android downloads (cleaning partial staging/SAF files).
     * 4. Resets [OAuthSessionManager] back to IDLE and clears any encrypted pending record.
     */
    fun performLogout(): OAuthStatusSnapshot {
        authEpoch.incrementAndGet()
        oauthExchanger.cancelActiveExchange()
        butlerManager.cancelAllRequests(reason = "user_logout")
        downloadManager.cancelAllForLogout()
        return oauthSessionManager.resetSession()
    }

    internal fun dispatchDownloadProgress(snapshot: AndroidDownloadManager.DownloadSnapshot) {
        for (listener in downloadListeners) {
            try {
                listener.onProgress(snapshot)
            } catch (_: Throwable) {
                // Keep download pipeline resilient against UI teardown.
            }
        }
    }

    companion object {
        @Volatile
        private var instance: AuthenticatedSessionHost? = null

        fun getInstance(context: Context): AuthenticatedSessionHost {
            return instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also {
                    instance = it
                }
            }
        }

        private fun build(appContext: Context): AuthenticatedSessionHost {
            val butlerManager = ButlerProcessManager.getInstance(appContext)
            val safManager = SafDirectoryManager(appContext)
            val safFileOps = SafFileOperations(appContext, safManager)
            val runtimeOAuthConfig = AndroidOAuthConfig.forBuild()
            val callbackRouter = OAuthCallbackRouter(runtimeOAuthConfig.oauthConfig)
            val exchanger = ButlerOAuthRpcExchanger.forButlerProcessManager(butlerManager)
            val sessionManager = OAuthSessionManager(
                config = runtimeOAuthConfig.oauthConfig,
                store = OAuthEncryptedStore.forNoBackupDir(appContext),
                rpcExchanger = exchanger,
            )

            lateinit var host: AuthenticatedSessionHost
            val downloadManager = AndroidDownloadManager.createDefault(
                context = appContext,
                safManager = safManager,
                safFileOps = safFileOps,
                eventSink = AndroidDownloadManager.EventSink { snapshot ->
                    host.dispatchDownloadProgress(snapshot)
                },
            )
            host = AuthenticatedSessionHost(
                butlerManager = butlerManager,
                safManager = safManager,
                safFileOps = safFileOps,
                runtimeOAuthConfig = runtimeOAuthConfig,
                oauthCallbackRouter = callbackRouter,
                oauthExchanger = exchanger,
                oauthSessionManager = sessionManager,
                downloadManager = downloadManager,
            )
            // Reconcile orphaned staging .part files once per process start.
            downloadManager.recoverInterruptedDownloads()
            return host
        }
    }
}
