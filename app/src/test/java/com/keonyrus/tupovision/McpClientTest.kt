package com.keonyrus.tupovision

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpClientTest {
  @Test
  fun substitutePhotoReplacesPlaceholdersRecursively() {
    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
    val expectedB64 = Base64.getEncoder().encodeToString(jpeg)
    val input =
        JSONObject()
            .put("text", "test")
            .put("photo_base64", McpClient.PHOTO_BASE64)
            .put("nested", JSONArray().put(McpClient.PHOTO_DATA_URL))

    val out = McpClient.substitutePhoto(input, jpeg)
    assertEquals("test", out.getString("text"))
    assertEquals(expectedB64, out.getString("photo_base64"))
    assertEquals("data:image/jpeg;base64,$expectedB64", out.getJSONArray("nested").getString(0))
  }

  @Test
  fun sanitizeGeminiSchemaStripsUnsupportedKeys() {
    val raw =
        JSONObject()
            .put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject()
                    .put(
                        "tags",
                        JSONObject()
                            .put("type", JSONArray().put("array").put("null"))
                            .put("items", JSONObject().put("type", "string")),
                    ),
            )
    val clean = McpClient.sanitizeGeminiSchema(raw)
    assertFalse(clean.has("\$schema"))
    assertFalse(clean.has("additionalProperties"))
    assertEquals("OBJECT", clean.getString("type"))
    assertEquals(
        "ARRAY",
        clean.getJSONObject("properties").getJSONObject("tags").getString("type"),
    )
  }

  @Test
  fun fetchAndCallToolsOverStreamableHttp() = runBlocking {
    var capturedPhoto = ""
    val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val running = java.util.concurrent.atomic.AtomicBoolean(true)
    val worker =
        Thread {
              while (running.get()) {
                val sock =
                    try {
                      server.accept()
                    } catch (_: Exception) {
                      break
                    }
                sock.use { s ->
                  val input = BufferedInputStream(s.getInputStream())
                  val headerBytes = ArrayList<Byte>()
                  var prev4 = 0
                  while (true) {
                    val b = input.read()
                    if (b == -1) return@use
                    headerBytes.add(b.toByte())
                    prev4 = (prev4 shl 8) or (b and 0xFF)
                    if (prev4 == 0x0D0A0D0A) break
                  }
                  val headerText = String(headerBytes.toByteArray(), Charsets.UTF_8)
                  val headers =
                      headerText
                          .split("\r\n")
                          .drop(1)
                          .mapNotNull { line ->
                            val idx = line.indexOf(':')
                            if (idx <= 0) null
                            else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
                          }
                          .toMap()
                  val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                  val bodyBytes = ByteArray(contentLength)
                  var read = 0
                  while (read < contentLength) {
                    val r = input.read(bodyBytes, read, contentLength - read)
                    if (r < 0) break
                    read += r
                  }
                  val body = String(bodyBytes, Charsets.UTF_8)
                  val out = s.getOutputStream()

                  if (headers["authorization"] != "Bearer secret123") {
                    val respBody = """{"error":"unauthorized"}""".toByteArray()
                    out.write(
                        ("HTTP/1.1 401 Unauthorized\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${respBody.size}\r\n" +
                                "Connection: close\r\n\r\n")
                            .toByteArray(),
                    )
                    out.write(respBody)
                    out.flush()
                    return@use
                  }

                  val msg = JSONObject(body)
                  val id = msg.opt("id")
                  val method = msg.optString("method")
                  val reply =
                      when (method) {
                        "initialize" ->
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "result",
                                    JSONObject()
                                        .put("protocolVersion", "2025-11-25")
                                        .put("capabilities", JSONObject().put("tools", JSONObject()))
                                        .put(
                                            "serverInfo",
                                            JSONObject().put("name", "test").put("version", "1"),
                                        ),
                                )
                        "tools/list" ->
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "result",
                                    JSONObject()
                                        .put(
                                            "tools",
                                            JSONArray()
                                                .put(
                                                    JSONObject()
                                                        .put("name", "send_telegram_note")
                                                        .put("description", "Save note")
                                                        .put(
                                                            "inputSchema",
                                                            McpClient.defaultObjectSchema(),
                                                        ),
                                                ),
                                        ),
                                )
                        "tools/call" -> {
                          val args = msg.getJSONObject("params").getJSONObject("arguments")
                          capturedPhoto = args.optString("photo_base64")
                          JSONObject()
                              .put("jsonrpc", "2.0")
                              .put("id", id)
                              .put(
                                  "result",
                                  JSONObject()
                                      .put(
                                          "content",
                                          JSONArray()
                                              .put(
                                                  JSONObject()
                                                      .put("type", "text")
                                                      .put("text", "saved:42"),
                                              ),
                                      )
                                      .put("isError", false),
                              )
                        }
                        else -> null
                      }

                  if (reply == null) {
                    out.write(
                        "HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                    out.flush()
                    return@use
                  }

                  val respBody = reply.toString().toByteArray()
                  out.write(
                      ("HTTP/1.1 200 OK\r\n" +
                              "Content-Type: application/json\r\n" +
                              "Mcp-Session-Id: sess-1\r\n" +
                              "Content-Length: ${respBody.size}\r\n" +
                              "Connection: close\r\n\r\n")
                          .toByteArray(),
                  )
                  out.write(respBody)
                  out.flush()
                }
              }
            }
            .apply {
              isDaemon = true
              start()
            }

    try {
      val url = "http://127.0.0.1:${server.localPort}/mcp"
      val tools = McpClient.fetchTools(url, "secret123")
      assertEquals(1, tools.size)
      assertEquals("send_telegram_note", tools[0].name)

      val jpeg = byteArrayOf(1, 2, 3, 4)
      val out =
          McpClient.callTool(
              url = url,
              token = "secret123",
              name = "send_telegram_note",
              arguments = JSONObject().put("text", "hi").put("photo_base64", McpClient.PHOTO_BASE64),
              photoJpeg = jpeg,
          )
      assertEquals("saved:42", out)
      assertEquals(Base64.getEncoder().encodeToString(jpeg), capturedPhoto)

      var rejected = false
      try {
        McpClient.fetchTools(url, "wrong")
      } catch (_: IOException) {
        rejected = true
      }
      assertTrue(rejected)
    } finally {
      running.set(false)
      runCatching { server.close() }
      worker.join(1000)
    }
  }
}
