package com.aide.mobilestudio.ai.model

import com.aide.mobilestudio.ai.provider.AuthStyle
import com.aide.mobilestudio.ai.provider.HttpRequest
import com.aide.mobilestudio.ai.provider.HttpTransport
import org.json.JSONObject

/**
 * Live model listing for OpenAI-compatible endpoints: `GET {baseUrl}/models`.
 *
 * Parsing is separate from transport so both are testable without a network.
 * The API key is only ever placed in the Authorization header (never a query
 * string), so it cannot leak through a logged URL.
 */
object ApiModelList {

    /** OpenAI style: `{"object":"list","data":[{"id":"gpt-4o"},…]}`. */
    fun parse(body: String): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val data = root.optJSONArray("data") ?: root.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<String>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i)
            val id = when {
                item != null -> item.optString("id").ifBlank { item.optString("name") }
                else -> data.optString(i)
            }
            if (id.isNotBlank()) out.add(id)
        }
        return out
    }

    fun modelsUrl(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        return if (base.endsWith("/models")) base else "$base/models"
    }
}

class ApiModelFetcher(
    private val transport: HttpTransport,
    private val timeoutMs: Int = 15_000,
) {

    /**
     * Returns the model ids the endpoint reports.
     *
     * @throws ApiModelException on HTTP failure, with the status named but no
     *   key or URL query in the message.
     */
    fun listModels(baseUrl: String, apiKey: String?, authStyle: AuthStyle = AuthStyle.BEARER): List<String> {
        if (baseUrl.isBlank()) throw ApiModelException("Base URL is empty")
        val headers = mutableMapOf("Accept" to "application/json")
        if (!apiKey.isNullOrBlank()) {
            when (authStyle) {
                AuthStyle.BEARER -> headers["Authorization"] = "Bearer $apiKey"
                AuthStyle.X_API_KEY -> headers["x-api-key"] = apiKey
                else -> Unit
            }
        }
        val response = transport.send(HttpRequest("GET", ApiModelList.modelsUrl(baseUrl), headers, null, timeoutMs))
        if (response.status !in 200..299) {
            throw ApiModelException(
                when (response.status) {
                    401, 403 -> "Authentication failed (HTTP ${response.status}) — check your API key"
                    404 -> "Model list API not found (HTTP 404)"
                    429 -> "Rate limited (HTTP 429) — try again shortly"
                    else -> "Failed to fetch model list (HTTP ${response.status})"
                }
            )
        }
        return ApiModelList.parse(response.body)
    }
}

class ApiModelException(message: String) : Exception(message)
