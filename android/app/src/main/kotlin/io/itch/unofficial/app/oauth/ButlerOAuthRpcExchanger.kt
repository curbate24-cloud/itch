package io.itch.unofficial.app.oauth

import io.itch.unofficial.app.ButlerProcessManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Kotlin implementation of [OAuthRpcExchanger] backed by Butler's
 * `Profile.LoginWithOAuthCode` JSON-RPC method.
 *
 * Security guarantees:
 * - Passes `code`, `codeVerifier`, `redirectUri`, and `clientId` directly from Kotlin to Butler.
 * - Never exposes `code`, `codeVerifier`, `cookie`, or raw RPC payloads to JavaScript or logs.
 * - Strictly drops the returned `cookie` entry from the exchange result.
 * - Parses only allowlisted [SafeProfile] and [SafeUser] fields with structural validation.
 * - Supports caller-initiated RPC cancellation without killing the shared Butler daemon.
 *
 * Transport payloads use plain Kotlin [Map] objects so the core exchanger logic, cookie
 * stripping, and error scrubbing are deterministically testable on the JVM without Android
 * `org.json` stub errors.
 */
class ButlerOAuthRpcExchanger(
    private val transport: RpcTransport,
) : OAuthRpcExchanger {

    /**
     * Minimal injectable transport for deterministic JVM testing without spawning Butler.
     */
    interface RpcTransport {
        @Throws(ButlerProcessManager.ButlerException::class)
        fun call(
            method: String,
            params: Map<String, Any?>,
            clientRequestId: String,
            timeoutMs: Long,
        ): Map<String, Any?>

        fun cancel(clientRequestId: String): Boolean = false
    }

    private val activeRequestId = AtomicReference<String?>(null)

    /**
     * Cancels any currently in-flight `Profile.LoginWithOAuthCode` RPC request.
     * Safe to invoke from any thread; returns `true` if a request ID was dispatched to cancel.
     */
    fun cancelActiveExchange(): Boolean {
        val requestId = activeRequestId.getAndSet(null) ?: return false
        return try {
            transport.cancel(requestId)
        } catch (_: Throwable) {
            false
        }
    }

    override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
        if (request.code.isBlank() || request.codeVerifier.isBlank()) {
            return OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.INVALID_CALLBACK,
                safeMessage = "Missing authorization credentials for sign-in exchange.",
            )
        }
        if (request.redirectUri.isBlank() || request.clientId.isBlank()) {
            return OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.INVALID_CONFIG,
                safeMessage = "OAuth exchange configuration is incomplete.",
            )
        }

        val params = LinkedHashMap<String, Any?>(5).apply {
            put("code", request.code)
            put("codeVerifier", request.codeVerifier)
            put("redirectUri", request.redirectUri)
            put("clientId", request.clientId)
            if (!request.deviceInfo.isNullOrBlank()) {
                put("deviceInfo", request.deviceInfo)
            }
        }

        val requestId = "$REQUEST_ID_PREFIX${UUID.randomUUID()}"
        activeRequestId.set(requestId)

        val rawResponse: Map<String, Any?> = try {
            transport.call(
                method = RPC_METHOD,
                params = params,
                clientRequestId = requestId,
                timeoutMs = request.timeoutMs,
            )
        } catch (ex: ButlerProcessManager.ButlerException) {
            return mapButlerException(ex, request)
        } catch (_: Throwable) {
            return OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
                safeMessage = "Sign-in service is currently unavailable.",
            )
        } finally {
            activeRequestId.compareAndSet(requestId, null)
        }

        return parseExchangeResponse(rawResponse)
    }

    private fun mapButlerException(
        ex: ButlerProcessManager.ButlerException,
        request: OAuthExchangeRequest,
    ): OAuthExchangeResult.Failure {
        val secrets = listOf(request.code, request.codeVerifier)
        return when (ex.code) {
            ButlerProcessManager.CODE_TIMEOUT -> OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_TIMEOUT,
                safeMessage = "Sign-in timed out while contacting itch.io.",
            )

            ButlerProcessManager.CODE_CANCELLED -> OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.CANCELLED,
                safeMessage = "Sign-in was cancelled.",
            )

            ButlerProcessManager.CODE_UNAVAILABLE -> OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
                safeMessage = "Sign-in service is currently unavailable.",
            )

            ButlerProcessManager.CODE_RPC_ERROR -> {
                val safeMsg = sanitizeRpcMessage(ex.message, secrets)
                OAuthExchangeResult.Failure(
                    errorCode = OAuthErrorCode.EXCHANGE_RPC_ERROR,
                    safeMessage = safeMsg,
                )
            }

            else -> OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
                safeMessage = "Sign-in exchange failed.",
            )
        }
    }

    companion object {
        const val RPC_METHOD = "Profile.LoginWithOAuthCode"
        private const val REQUEST_ID_PREFIX = "oauth-exchange-"
        private const val MAX_ERROR_MESSAGE_LENGTH = 200

        /**
         * Creates a live exchanger connected to the singleton [ButlerProcessManager].
         *
         * `ButlerProcessManager.call(...)` automatically handles starting or restarting Butler
         * if it is stopped or died prior to the exchange.
         */
        @JvmStatic
        fun forButlerProcessManager(
            butlerManager: ButlerProcessManager,
        ): ButlerOAuthRpcExchanger {
            return ButlerOAuthRpcExchanger(
                transport = object : RpcTransport {
                    override fun call(
                        method: String,
                        params: Map<String, Any?>,
                        clientRequestId: String,
                        timeoutMs: Long,
                    ): Map<String, Any?> {
                        val jsonParams = JSONObject().apply {
                            for ((key, value) in params) {
                                put(key, value ?: JSONObject.NULL)
                            }
                        }
                        val outcome = butlerManager.call(
                            method = method,
                            params = jsonParams,
                            clientRequestId = clientRequestId,
                            timeoutMs = timeoutMs,
                        )
                        val result = outcome.result
                        if (result is JSONObject) {
                            return jsonObjectToMap(result)
                        }
                        throw ButlerProcessManager.ButlerException(
                            code = ButlerProcessManager.CODE_INVALID_REQUEST,
                            message = "Butler returned an unexpected payload type for $method.",
                        )
                    }

                    override fun cancel(clientRequestId: String): Boolean {
                        return butlerManager.cancelRequest(clientRequestId)
                    }
                },
            )
        }

        /**
         * Converts an Android [JSONObject] into a plain Kotlin [Map] while explicitly skipping
         * top-level `cookie` keys so cookie values are never even copied into Kotlin heap maps.
         */
        private fun jsonObjectToMap(json: JSONObject): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "cookie") {
                    continue
                }
                val value = json.opt(key)
                map[key] = when (value) {
                    null, JSONObject.NULL -> null
                    is JSONObject -> jsonObjectToMap(value)
                    is JSONArray -> null // Profile/User allowlist contains no array fields.
                    else -> value
                }
            }
            return map
        }

        /**
         * Strictly extracts allowlisted [SafeProfile] and [SafeUser] fields from Butler's
         * `Profile.LoginWithOAuthCode` response.
         *
         * The `cookie` field (and any other unexpected keys) are intentionally discarded.
         */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun parseExchangeResponse(rawResponse: Map<String, Any?>): OAuthExchangeResult {
            // Explicitly ignore `cookie` without inspecting or logging its contents.
            val profileMap = rawResponse["profile"] as? Map<String, Any?>
                ?: return invalidResponse("Sign-in response did not include a profile.")

            val profileId = toPositiveLong(profileMap["id"])
                ?: return invalidResponse("Sign-in response contained an invalid profile ID.")

            val lastConnected = (profileMap["lastConnected"] as? String)?.trim().orEmpty()
            val userMap = profileMap["user"] as? Map<String, Any?>
                ?: return invalidResponse("Sign-in response did not include user details.")

            val userId = toPositiveLong(userMap["id"])
            val username = (userMap["username"] as? String)?.trim().orEmpty()
            if (userId == null || username.isEmpty()) {
                return invalidResponse("Sign-in response contained invalid user details.")
            }

            val user = SafeUser(
                id = userId,
                username = username,
                displayName = (userMap["displayName"] as? String)?.trim().orEmpty(),
                developer = userMap["developer"] as? Boolean ?: false,
                pressUser = userMap["pressUser"] as? Boolean ?: false,
                url = sanitizeOptionalUrl(userMap["url"] as? String),
                coverUrl = sanitizeOptionalUrl(userMap["coverUrl"] as? String),
                stillCoverUrl = sanitizeOptionalUrl(userMap["stillCoverUrl"] as? String),
            )

            val profile = SafeProfile(
                id = profileId,
                lastConnected = lastConnected,
                user = user,
            )

            return OAuthExchangeResult.Success(profile)
        }

        private fun toPositiveLong(value: Any?): Long? {
            val number = when (value) {
                is Long -> value
                is Int -> value.toLong()
                is Short -> value.toLong()
                is Byte -> value.toLong()
                is Double -> if (value.isFinite() && value % 1.0 == 0.0) value.toLong() else null
                is Float -> if (value.isFinite() && value % 1.0 == 0.0) value.toLong() else null
                else -> null
            }
            return if (number != null && number > 0L) number else null
        }

        private fun invalidResponse(message: String): OAuthExchangeResult.Failure {
            return OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_INVALID_RESPONSE,
                safeMessage = message,
            )
        }

        private fun sanitizeOptionalUrl(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                trimmed
            } else {
                ""
            }
        }

        internal fun sanitizeRpcMessage(
            rawMessage: String?,
            secrets: List<String>,
        ): String {
            var clean = rawMessage?.trim().orEmpty()
            for (secret in secrets) {
                if (secret.isNotEmpty()) {
                    clean = clean.replace(secret, "[REDACTED]")
                }
            }
            // Also scrub common cookie/token keywords if a server error echoed raw JSON/headers.
            if (
                clean.contains("cookie", ignoreCase = true) ||
                clean.contains("authorization", ignoreCase = true) ||
                clean.contains("code_verifier", ignoreCase = true) ||
                clean.contains("codeVerifier", ignoreCase = true) ||
                clean.contains("access_token", ignoreCase = true)
            ) {
                return "Sign-in was rejected by itch.io."
            }
            clean = buildString(clean.length.coerceAtMost(MAX_ERROR_MESSAGE_LENGTH)) {
                for (ch in clean) {
                    if (length >= MAX_ERROR_MESSAGE_LENGTH) break
                    append(if (ch.code in 0x00..0x1F || ch.code == 0x7F) ' ' else ch)
                }
            }.trim()
            return clean.ifEmpty { "Sign-in was rejected by itch.io." }
        }
    }
}
