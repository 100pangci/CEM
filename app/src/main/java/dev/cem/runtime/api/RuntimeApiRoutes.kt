package dev.cem.runtime.api

import kotlinx.serialization.json.JsonPrimitive

/**
 * `runtime` methods that can be answered from the installation itself.
 *
 * `getVersion`, `getManifest` and `getURL` are synchronous in Chrome; the JavaScript binding may
 * serve them from metadata, but the same semantics are registered here for other callers.
 * `getURL` only works when the host opts in with a verified extension resource base.
 */
internal fun runtimeApiRoutes(
    platformInfo: PlatformInfo,
): List<ApiRoute<ExtensionApiCaller>> = listOf(
    apiRoute("runtime.getPlatformInfo", null, 0..0) { _, _ ->
        ApiResult.Value(platformInfo.toJson())
    },
    apiRoute("runtime.getVersion", null, 0..0) { caller, _ ->
        val version = caller.manifestJson.stringOrNull("version")
            ?: throw ApiFailureException(ApiErrors.API_UNAVAILABLE, "manifest has no version")
        ApiResult.Value(JsonPrimitive(version))
    },
    apiRoute("runtime.getManifest", null, 0..0) { caller, _ ->
        ApiResult.Value(caller.manifestJson)
    },
    apiRoute("runtime.getURL", null, 1..1) { caller, args ->
        val base = caller.extensionResourceBase?.takeIf(::isVerifiedResourceBase)
            ?: throw ApiFailureException(
                ApiErrors.API_UNAVAILABLE,
                "no verified extension resource origin is available",
            )
        val path = args.stringAt(0, "path")
        if (path.length > MAX_PATH_CHARS || path.any { it.isISOControl() }) {
            throw IllegalArgumentException("path is not a valid relative resource path")
        }
        // Chrome treats a leading slash as extension-root relative. The base is host-verified and
        // always ends in '/', so no scheme or authority can be selected by the argument.
        ApiResult.Value(JsonPrimitive(base + path.removePrefix("/")))
    },
)

private const val MAX_PATH_CHARS = 8_192

private fun isVerifiedResourceBase(value: String): Boolean =
    value.length in 1..256 &&
        value.startsWith("chrome-extension://") &&
        value.endsWith("/") &&
        value.none { it.isISOControl() || it.isWhitespace() }
