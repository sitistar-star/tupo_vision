package com.keonyrus.tupovision

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class McpToolDef(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
)

/**
 * Lightweight MCP Streamable HTTP client (JSON-RPC 2.0 over POST with optional Bearer token).
 * Substitutes `"visor:photo"` and `"visor:photo-url"` placeholders with the glasses camera frame.
 */
object McpClient {
  const val PHOTO_BASE64 = "visor:photo"
  const val PHOTO_DATA_URL = "visor:photo-url"
  private const val PROTOCOL_VERSION = "2025-11-25"
  private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

  private val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
  }

  suspend fun fetchTools(url: String, token: String): List<McpToolDef> =
      withContext(Dispatchers.IO) {
        val cleanUrl = normalizeUrl(url)
        val sessionId = initialize(cleanUrl, token)
        val listReply =
            rpc(
                url = cleanUrl,
                token = token,
                sessionId = sessionId,
                message =
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 2)
                        .put("method", "tools/list")
                        .put("params", JSONObject()),
            )
        val toolsArray = listReply.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
        val out = ArrayList<McpToolDef>(toolsArray.length())
        for (i in 0 until toolsArray.length()) {
          val obj = toolsArray.optJSONObject(i) ?: continue
          val name = obj.optString("name").trim()
          if (name.isEmpty()) continue
          val desc = obj.optString("description").trim()
          val schema = obj.optJSONObject("inputSchema") ?: defaultObjectSchema()
          out.add(McpToolDef(name = name, description = desc, inputSchema = schema))
        }
        out
      }

  suspend fun callTool(
      url: String,
      token: String,
      name: String,
      arguments: JSONObject,
      photoJpeg: ByteArray?,
  ): String =
      withContext(Dispatchers.IO) {
        val cleanUrl = normalizeUrl(url)
        val sessionId = initialize(cleanUrl, token)
        val preparedArgs = substitutePhoto(arguments, photoJpeg)
        val reply =
            rpc(
                url = cleanUrl,
                token = token,
                sessionId = sessionId,
                message =
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 3)
                        .put("method", "tools/call")
                        .put(
                            "params",
                            JSONObject().put("name", name).put("arguments", preparedArgs),
                        ),
            )
        if (reply.has("error")) {
          val err = reply.optJSONObject("error")
          throw IOException(err?.optString("message")?.ifBlank { "MCP error" } ?: "MCP error")
        }
        val result = reply.optJSONObject("result") ?: JSONObject()
        val content = result.optJSONArray("content") ?: JSONArray()
        val textParts = ArrayList<String>()
        for (i in 0 until content.length()) {
          val part = content.optJSONObject(i) ?: continue
          if (part.optString("type") == "text") {
            val text = part.optString("text")
            if (text.isNotEmpty()) textParts.add(text)
          }
        }
        val joined = textParts.joinToString("\n").ifBlank { result.toString() }
        if (result.optBoolean("isError", false)) {
          throw IOException(joined)
        }
        joined
      }

  private fun initialize(url: String, token: String): String? {
    val initParams =
        JSONObject()
            .put("protocolVersion", PROTOCOL_VERSION)
            .put("capabilities", JSONObject())
            .put(
                "clientInfo",
                JSONObject().put("name", "TupoVision").put("version", "0.2.0"),
            )
    var sessionId: String? = null
    rpc(
        url = url,
        token = token,
        sessionId = null,
        message =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "initialize")
                .put("params", initParams),
        onSessionId = { sessionId = it },
    )
    // Best-effort initialized notification; servers accept 200/202/204.
    runCatching {
      post(
          url = url,
          token = token,
          sessionId = sessionId,
          body =
              JSONObject()
                  .put("jsonrpc", "2.0")
                  .put("method", "notifications/initialized")
                  .put("params", JSONObject()),
      )
    }
    return sessionId
  }

  private fun rpc(
      url: String,
      token: String,
      sessionId: String?,
      message: JSONObject,
      onSessionId: ((String?) -> Unit)? = null,
  ): JSONObject {
    val (status, sid, ctype, body) = post(url, token, sessionId, message)
    onSessionId?.invoke(sid)
    if (status !in 200..299) {
      throw IOException("MCP HTTP $status: ${body.take(180)}")
    }
    val reply =
        if (ctype.contains("text/event-stream", ignoreCase = true)) {
          extractSseResponse(body, message.opt("id"))
        } else {
          parseJsonReply(body, message.opt("id"))
        }
    return reply ?: throw IOException("Empty or invalid MCP response")
  }

  private data class HttpReply(
      val status: Int,
      val sessionId: String?,
      val contentType: String,
      val body: String,
  )

  private fun post(url: String, token: String, sessionId: String?, body: JSONObject): HttpReply {
    val builder =
        Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
    if (token.isNotBlank()) {
      val bearer =
          if (token.trim().startsWith("Bearer ", ignoreCase = true)) token.trim()
          else "Bearer ${token.trim()}"
      builder.header("Authorization", bearer)
    }
    if (!sessionId.isNullOrBlank()) {
      builder.header("Mcp-Session-Id", sessionId)
    }
    client.newCall(builder.build()).execute().use { response ->
      return HttpReply(
          status = response.code,
          sessionId = response.header("Mcp-Session-Id"),
          contentType = response.header("Content-Type").orEmpty(),
          body = response.body?.string().orEmpty(),
      )
    }
  }

  private fun parseJsonReply(raw: String, id: Any?): JSONObject? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("[")) {
      val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        if (id == null || obj.opt("id")?.toString() == id.toString()) return obj
      }
      return null
    }
    return runCatching { JSONObject(trimmed) }.getOrNull()
  }

  private fun extractSseResponse(raw: String, id: Any?): JSONObject? {
    val data = StringBuilder()
    var lastObj: JSONObject? = null
    for (line in raw.lines()) {
      if (line.isEmpty()) {
        if (data.isNotEmpty()) {
          val obj = parseJsonReply(data.toString(), id)
          if (obj != null && (id == null || obj.opt("id")?.toString() == id.toString())) {
            return obj
          }
          if (obj != null) lastObj = obj
          data.setLength(0)
        }
        continue
      }
      if (line.startsWith("data:")) {
        if (data.isNotEmpty()) data.append('\n')
        data.append(line.substring(5).trimStart())
      }
    }
    if (data.isNotEmpty()) {
      val obj = parseJsonReply(data.toString(), id)
      if (obj != null) return obj
    }
    return lastObj
  }

  fun substitutePhoto(arguments: JSONObject, photoJpeg: ByteArray?): JSONObject {
    val base64 =
        if (photoJpeg != null) Base64.getEncoder().encodeToString(photoJpeg) else ""
    fun walk(value: Any?): Any? =
        when (value) {
          PHOTO_BASE64 -> base64
          PHOTO_DATA_URL -> if (base64.isEmpty()) "" else "data:image/jpeg;base64,$base64"
          is JSONObject ->
              JSONObject().also { out ->
                val keys = value.keys()
                while (keys.hasNext()) {
                  val k = keys.next()
                  out.put(k, walk(value.opt(k)))
                }
              }
          is JSONArray ->
              JSONArray().also { out ->
                for (i in 0 until value.length()) out.put(walk(value.opt(i)))
              }
          else -> value
        }
    return walk(arguments) as JSONObject
  }

  fun normalizeUrl(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
      "MCP URL must start with http:// or https://"
    }
    return trimmed
  }

  fun sanitizeGeminiSchema(schema: JSONObject): JSONObject {
    val clean = JSONObject()
    val rawType = schema.opt("type")
    val typeStr =
        when (rawType) {
          is String -> rawType
          is JSONArray -> {
            var chosen = "string"
            for (i in 0 until rawType.length()) {
              val t = rawType.optString(i)
              if (t.isNotEmpty() && t != "null") {
                chosen = t
                break
              }
            }
            chosen
          }
          else -> "object"
        }
    clean.put("type", typeStr.uppercase())
    val desc = schema.optString("description")
    if (desc.isNotEmpty()) clean.put("description", desc)

    val enumArr = schema.optJSONArray("enum")
    if (enumArr != null && enumArr.length() > 0) clean.put("enum", enumArr)

    val props = schema.optJSONObject("properties")
    if (props != null) {
      val cleanProps = JSONObject()
      val keys = props.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        props.optJSONObject(k)?.let { cleanProps.put(k, sanitizeGeminiSchema(it)) }
      }
      clean.put("properties", cleanProps)
    }

    val items = schema.optJSONObject("items")
    if (items != null) clean.put("items", sanitizeGeminiSchema(items))

    val required = schema.optJSONArray("required")
    if (required != null && required.length() > 0) clean.put("required", required)

    return clean
  }

  fun defaultObjectSchema(): JSONObject =
      JSONObject().put("type", "object").put("properties", JSONObject())
}
