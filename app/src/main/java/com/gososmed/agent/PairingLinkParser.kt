package com.gososmed.agent

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure domain parser for pairing links (`https://pair.bamsbung.id/pair-agent`,
 * `https://dev-pair.bamsbung.id/pair-agent`, and `gososmed://pair`) plus QR payloads.
 *
 * Enforces a strict WebSocket host allowlist and static enum mapping for `return_to`
 * so untrusted links cannot hijack the agent WebSocket or trigger open redirects.
 */
object PairingLinkParser {

    val PROD_WS_HOST: String = extractHost(BuildConfig.PROD_WS_URL)
    val DEV_WS_HOST: String = extractHost(BuildConfig.DEV_WS_URL)
    val EXPECTED_WS_PATH: String = extractPath(BuildConfig.PROD_WS_URL).ifEmpty { "/v1/agent/ws" }

    val PROD_PAIR_HOST: String = BuildConfig.PROD_PAIR_HOST.lowercase()
    val DEV_PAIR_HOST: String = BuildConfig.DEV_PAIR_HOST.lowercase()

    val PROD_TWA_PACKAGE: String = BuildConfig.PROD_TWA_PACKAGE
    val DEV_TWA_PACKAGE: String = BuildConfig.DEV_TWA_PACKAGE

    private val CODE_REGEX = Regex("^[A-Z0-9]{6,16}$")
    private val TRUSTED_WS_HOSTS: Set<String> = setOf(PROD_WS_HOST, DEV_WS_HOST).filter { it.isNotEmpty() }.toSet()

    private fun extractHost(url: String): String = try {
        URI(url).host?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun extractPath(url: String): String = try {
        URI(url).path.orEmpty()
    } catch (_: Exception) {
        ""
    }

    enum class TargetEnv(
        val wireValue: String,
        val wsUrl: String,
        val dashboardBaseUrl: String,
        val twaPackage: String
    ) {
        PROD("prod", BuildConfig.PROD_WS_URL, BuildConfig.PROD_DASHBOARD_URL, PROD_TWA_PACKAGE),
        DEV("dev", BuildConfig.DEV_WS_URL, BuildConfig.DEV_DASHBOARD_URL, DEV_TWA_PACKAGE)
    }

    enum class ReturnTarget(val wireValue: String) {
        NONE("none"),
        BYOD("byod"),
        DEVICES("devices")
    }

    enum class ClientSurface(val wireValue: String) {
        WEB("web"),
        PLAY_TWA("play_twa")
    }

    enum class RejectReason {
        MISSING_CODE,
        INVALID_CODE_FORMAT,
        UNTRUSTED_WS_HOST,
        INVALID_WS_SCHEME,
        INVALID_WS_PATH
    }

    data class ParsedPairingLink(
        val code: String,
        val wsUrl: String,
        val env: TargetEnv,
        val explicitEnv: Boolean,
        val returnTarget: ReturnTarget,
        val surface: ClientSurface,
        val requiresUserConfirmation: Boolean = false
    ) {
        fun buildReturnUrl(): String? {
            val suffix = if (surface == ClientSurface.PLAY_TWA) "&source=play_twa" else ""
            return when (returnTarget) {
                ReturnTarget.NONE -> null
                ReturnTarget.BYOD -> "${env.dashboardBaseUrl}?paired=1$suffix"
                ReturnTarget.DEVICES -> "${env.dashboardBaseUrl}?tab=devices&paired=1$suffix"
            }
        }
    }

    sealed class Result {
        data class Valid(val link: ParsedPairingLink) : Result()
        data class Rejected(val reason: RejectReason, val detail: String) : Result()
        object NotPairingLink : Result()
    }

    fun parseUri(
        rawUri: String?,
        defaultWsUrl: String = BuildConfig.DEFAULT_WS_URL,
        isDebug: Boolean = BuildConfig.DEBUG
    ): Result {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return Result.NotPairingLink

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return Result.NotPairingLink
        }

        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty().trimEnd('/')

        val hostImpliedEnv: TargetEnv? = when {
            scheme == "gososmed" && host == "pair" -> null
            scheme == "https" && host == PROD_PAIR_HOST && (path == "/pair-agent" || path == "/agent") -> TargetEnv.PROD
            scheme == "https" && host == DEV_PAIR_HOST && (path == "/pair-agent" || path == "/agent") -> TargetEnv.DEV
            else -> return Result.NotPairingLink
        }

        val params = parseQueryParams(uri.rawQuery)

        val rawCode = params["code"]?.trim()?.uppercase().orEmpty()
        if (rawCode.isEmpty()) {
            return Result.Rejected(RejectReason.MISSING_CODE, "Parameter code kosong")
        }
        if (!CODE_REGEX.matches(rawCode)) {
            return Result.Rejected(RejectReason.INVALID_CODE_FORMAT, "Format kode pairing tidak valid")
        }

        val explicitEnvParam: TargetEnv? = when (params["env"]?.trim()?.lowercase()) {
            "prod" -> TargetEnv.PROD
            "dev" -> TargetEnv.DEV
            else -> null
        }

        val returnTarget = when (params["return_to"]?.trim()?.lowercase()) {
            "byod" -> ReturnTarget.BYOD
            "devices" -> ReturnTarget.DEVICES
            else -> ReturnTarget.NONE
        }

        val surface = when (params["surface"]?.trim()?.lowercase()) {
            "play_twa" -> ClientSurface.PLAY_TWA
            else -> ClientSurface.WEB
        }

        val rawWs = params["ws"]?.trim().orEmpty()
        if (rawWs.isNotEmpty()) {
            val wsCheck = validateWsParam(rawWs, isDebug)
            when (wsCheck) {
                is WsCheck.Rejected -> return Result.Rejected(wsCheck.reason, wsCheck.detail)
                is WsCheck.Trusted -> {
                    val resolvedEnv = explicitEnvParam ?: hostImpliedEnv ?: wsCheck.env
                    val resolvedWsUrl = if (explicitEnvParam != null) resolvedEnv.wsUrl else wsCheck.normalizedUrl
                    return Result.Valid(
                        ParsedPairingLink(
                            code = rawCode,
                            wsUrl = resolvedWsUrl,
                            env = resolvedEnv,
                            explicitEnv = true,
                            returnTarget = returnTarget,
                            surface = surface,
                            requiresUserConfirmation = false
                        )
                    )
                }
                is WsCheck.DebugLan -> {
                    val resolvedEnv = explicitEnvParam ?: hostImpliedEnv ?: TargetEnv.DEV
                    return Result.Valid(
                        ParsedPairingLink(
                            code = rawCode,
                            wsUrl = wsCheck.rawUrl,
                            env = resolvedEnv,
                            explicitEnv = true,
                            returnTarget = returnTarget,
                            surface = surface,
                            requiresUserConfirmation = true
                        )
                    )
                }
            }
        }

        val resolvedEnv = explicitEnvParam ?: hostImpliedEnv ?: inferEnvFromUrl(defaultWsUrl)
        val explicitEnv = explicitEnvParam != null || hostImpliedEnv != null
        return Result.Valid(
            ParsedPairingLink(
                code = rawCode,
                wsUrl = resolvedEnv.wsUrl,
                env = resolvedEnv,
                explicitEnv = explicitEnv,
                returnTarget = returnTarget,
                surface = surface,
                requiresUserConfirmation = false
            )
        )
    }

    fun parseQrPayload(
        raw: String?,
        defaultWsUrl: String = BuildConfig.DEFAULT_WS_URL,
        isDebug: Boolean = BuildConfig.DEBUG
    ): Result {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return Result.Rejected(RejectReason.MISSING_CODE, "QR Code kosong")
        }
        val lower = trimmed.lowercase()
        if (lower.startsWith("gososmed://") || lower.startsWith("https://") || lower.startsWith("http://")) {
            val uriResult = parseUri(trimmed, defaultWsUrl, isDebug)
            return if (uriResult is Result.NotPairingLink) {
                Result.Rejected(RejectReason.UNTRUSTED_WS_HOST, "URL QR bukan tautan pairing GoSosmed yang sah")
            } else {
                uriResult
            }
        }
        val code = trimmed.uppercase()
        if (!CODE_REGEX.matches(code)) {
            return Result.Rejected(RejectReason.INVALID_CODE_FORMAT, "Kode QR bukan kode pairing 6-16 karakter")
        }
        val env = inferEnvFromUrl(defaultWsUrl)
        return Result.Valid(
            ParsedPairingLink(
                code = code,
                wsUrl = defaultWsUrl.ifBlank { env.wsUrl },
                env = env,
                explicitEnv = false,
                returnTarget = ReturnTarget.NONE,
                surface = ClientSurface.WEB,
                requiresUserConfirmation = false
            )
        )
    }

    fun inferEnvFromUrl(url: String?): TargetEnv {
        return if (url?.contains("dev-api", ignoreCase = true) == true) {
            TargetEnv.DEV
        } else {
            TargetEnv.PROD
        }
    }

    private sealed class WsCheck {
        data class Trusted(val env: TargetEnv, val normalizedUrl: String) : WsCheck()
        data class DebugLan(val rawUrl: String) : WsCheck()
        data class Rejected(val reason: RejectReason, val detail: String) : WsCheck()
    }

    private fun validateWsParam(rawWs: String, isDebug: Boolean): WsCheck {
        val wsUri = try {
            URI(rawWs)
        } catch (_: Exception) {
            return WsCheck.Rejected(RejectReason.INVALID_WS_SCHEME, "URL ws tidak valid")
        }

        val wsScheme = wsUri.scheme?.lowercase().orEmpty()
        val wsHost = wsUri.host?.lowercase().orEmpty()
        val wsPath = wsUri.path.orEmpty()

        if (wsScheme != "wss" && !(isDebug && wsScheme == "ws")) {
            return WsCheck.Rejected(RejectReason.INVALID_WS_SCHEME, "Skema ws tidak diizinkan: $wsScheme")
        }

        if (wsHost in TRUSTED_WS_HOSTS) {
            if (wsScheme != "wss") {
                return WsCheck.Rejected(RejectReason.INVALID_WS_SCHEME, "Host produksi/dev wajib wss://")
            }
            if (wsPath != EXPECTED_WS_PATH) {
                return WsCheck.Rejected(RejectReason.INVALID_WS_PATH, "Path ws tidak diizinkan: $wsPath")
            }
            val env = if (wsHost == DEV_WS_HOST) TargetEnv.DEV else TargetEnv.PROD
            return WsCheck.Trusted(env, env.wsUrl)
        }

        if (isDebug && isPrivateLanHost(wsHost)) {
            if (wsPath.isNotEmpty() && wsPath != EXPECTED_WS_PATH) {
                return WsCheck.Rejected(RejectReason.INVALID_WS_PATH, "Path ws LAN tidak diizinkan: $wsPath")
            }
            return WsCheck.DebugLan(rawWs)
        }

        return WsCheck.Rejected(RejectReason.UNTRUSTED_WS_HOST, "Host server tidak tepercaya: $wsHost")
    }

    internal fun isPrivateLanHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 10 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31)
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = decodePart(if (idx >= 0) pair.substring(0, idx) else pair)
            val value = if (idx >= 0) decodePart(pair.substring(idx + 1)) else ""
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun decodePart(part: String): String {
        return try {
            URLDecoder.decode(part, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            part
        }
    }
}
