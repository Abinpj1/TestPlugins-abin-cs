package com.example

import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

class NepuLocalProxy(
    private val client: okhttp3.OkHttpClient,
    private val baseUrl: String,
    private val userAgent: String,
    private val cookieProvider: () -> String,
) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    var port: Int = 0
        private set

    val isClosed: Boolean
        get() = serverSocket == null || serverSocket?.isClosed == true

    init {
        try {
            serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            port = serverSocket!!.localPort
            executor.execute {
                while (serverSocket?.isClosed == false) {
                    try {
                        val socket = serverSocket!!.accept()
                        executor.execute { handleSocket(socket) }
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {}
    }

    fun getProxyUrl(targetUrl: String, headers: okhttp3.Headers?): String {
        if (port == 0) return targetUrl
        val encodedUrl = Base64.encodeToString(targetUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val headersStr = headers?.let { h ->
            val sb = StringBuilder()
            for (i in 0 until h.size) {
                sb.append(h.name(i)).append(":").append(h.value(i)).append("\n")
            }
            sb.toString()
        } ?: ""
        val encodedHeaders = Base64.encodeToString(headersStr.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val ext = if (targetUrl.contains(".m3u8") || targetUrl.contains("mpegurl")) "playlist.m3u8" else "segment.ts"
        return "http://127.0.0.1:$port/proxy/$ext?url=$encodedUrl&headers=$encodedHeaders"
    }

    private fun handleSocket(socket: Socket) {
        var targetUrl = ""
        try {
            val input = socket.getInputStream()
            val reader = input.bufferedReader()
            val firstLine = reader.readLine() ?: return
            val parts = firstLine.split(" ")
            if (parts.size < 2) return
            val path = parts[1]

            if (!path.startsWith("/proxy")) {
                sendError(socket, 404, "Not Found")
                return
            }

            val httpUrl = ("http://127.0.0.1$path").toHttpUrl()
            val encodedUrl = httpUrl.queryParameter("url")
            val encodedHeaders = httpUrl.queryParameter("headers") ?: ""

            if (encodedUrl.isNullOrEmpty()) {
                sendError(socket, 400, "Missing url parameter")
                return
            }

            targetUrl = String(Base64.decode(encodedUrl, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            if (targetUrl.contains("/_nepu_hls/")) {
                try {
                    val parsedUrl = targetUrl.toHttpUrl()
                    val pathSegments = parsedUrl.pathSegments
                    val sessionId = pathSegments[1]
                    val g = pathSegments[2].toIntOrNull() ?: 0
                    val uB64 = pathSegments.subList(3, pathSegments.size).joinToString("/")

                    val keyBody = okhttp3.FormBody.Builder()
                        .add("f", NepuProvider.hlsFile)
                        .add("s", sessionId)
                        .add("t", NepuProvider.tToken)
                        .add("n", NepuProvider.playerNonce)
                        .add("g", g.toString())
                        .build()

                    val savedUA: String? = userAgent
                    val keyHeadersBuilder = okhttp3.Headers.Builder()
                        .set("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                        .set("X-Requested-With", "XMLHttpRequest")
                        .set("Referer", "$baseUrl/")
                        .set("Origin", baseUrl)
                    val cookie = cookieProvider()
                    if (cookie.isNotBlank()) {
                        keyHeadersBuilder.set("Cookie", cookie)
                    }
                    if (!savedUA.isNullOrBlank()) {
                        keyHeadersBuilder.set("User-Agent", savedUA)
                    }
                    val keyHeaders = keyHeadersBuilder.build()

                    val keyRequest = Request.Builder()
                        .url("$baseUrl/ajax/hlskey")
                        .post(keyBody)
                        .headers(keyHeaders)
                        .build()

                    client.newCall(keyRequest).execute().use { keyResp ->
                        val keyJson = org.json.JSONObject((keyResp.body?.string() ?: ""))
                        if (keyJson.optBoolean("ok") && keyJson.has("k")) {
                            val k = keyJson.getString("k")
                            val decryptedUrl = decryptAesGcm(uB64, k)
                            if (decryptedUrl.isNotEmpty()) {
                                targetUrl = if (decryptedUrl.startsWith("http")) {
                                    decryptedUrl
                                } else {
                                    "$baseUrl/${decryptedUrl.removePrefix("/")}"
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            val isM3u8Request = targetUrl.contains(".m3u8") || targetUrl.contains("/ajax/hls") || path.contains(".m3u8") || path.contains("playlist.m3u8")

            val targetHeaders = okhttp3.Headers.Builder()
            if (encodedHeaders.isNotEmpty()) {
                val headersStr = String(Base64.decode(encodedHeaders, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
                headersStr.split("\n").forEach { line ->
                    val headerParts = line.split(":", limit = 2)
                    if (headerParts.size == 2) {
                        targetHeaders.set(headerParts[0].trim(), headerParts[1].trim())
                    }
                }
            }

            val savedUA: String? = userAgent
            if (targetHeaders.get("User-Agent").isNullOrEmpty() && !savedUA.isNullOrBlank()) {
                targetHeaders.set("User-Agent", savedUA)
            }

            if (targetHeaders.get("Referer").isNullOrEmpty()) {
                targetHeaders.set("Referer", "$baseUrl/")
            }
            if (targetUrl.contains("nepu.io")) {
                if (targetHeaders.get("Origin").isNullOrEmpty()) {
                    targetHeaders.set("Origin", baseUrl)
                }
                if (targetHeaders.get("Cookie").isNullOrEmpty()) {
                    val cookie = cookieProvider()
                    if (cookie.isNotBlank()) {
                        targetHeaders.set("Cookie", cookie)
                    }
                }
            }

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (line!!.isEmpty()) break
                val headerParts = line!!.split(":", limit = 2)
                if (headerParts.size == 2) {
                    val name = headerParts[0].trim()
                    val value = headerParts[1].trim()
                    if (name.equals("Range", ignoreCase = true) && !isM3u8Request) {
                        targetHeaders.set(name, value)
                    }
                }
            }

            val request = Request.Builder()
                .url(targetUrl)
                .headers(targetHeaders.build())
                .build()

            client.newCall(request).execute().use { response ->
                sendResponse(socket, response, targetUrl, encodedHeaders)
            }
        } catch (e: Exception) {
            try {
                sendError(socket, 500, e.message ?: "Internal Error")
            } catch (_: Exception) {}
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {}
        }
    }

    private fun sendResponse(socket: Socket, response: Response, targetUrl: String, encodedHeaders: String) {
        val out = socket.getOutputStream()
        val isM3u8 = targetUrl.contains(".m3u8") || targetUrl.contains("/ajax/hls") || response.header("Content-Type")?.contains("mpegurl") == true

        var modifiedContentBytes: ByteArray? = null
        if (isM3u8) {
            try {
                // Check if we have the content in cache (pre-fetched)
                val cachedContent = NepuProvider.m3u8Cache[targetUrl]
                val bodyString = cachedContent ?: (response.body?.string() ?: "")

                val modifiedContent = processM3u8(bodyString, targetUrl, encodedHeaders)
                modifiedContentBytes = modifiedContent.toByteArray()

                // Remove from cache after first use to save memory
                if (cachedContent != null) NepuProvider.m3u8Cache.remove(targetUrl)
            } catch (e: Exception) {}
        }

        out.write("HTTP/1.1 ${response.code} ${response.message}\r\n".toByteArray())

        val headers = response.headers
        for (i in 0 until headers.size) {
            val name = headers.name(i)
            val value = headers.value(i)
            if (name.equals("Connection", ignoreCase = true) ||
                name.equals("Transfer-Encoding", ignoreCase = true) ||
                name.equals("Content-Type", ignoreCase = true) ||
                (name.equals("Content-Length", ignoreCase = true) && isM3u8)
            ) {
                continue
            }
            out.write("$name: $value\r\n".toByteArray())
        }

        if (isM3u8 && modifiedContentBytes != null) {
            out.write("Content-Length: ${modifiedContentBytes.size}\r\n".toByteArray())
            out.write("Content-Type: application/vnd.apple.mpegurl\r\n".toByteArray())
        } else {
            val contentType = response.header("Content-Type") ?: "video/mp2t"
            out.write("Content-Type: $contentType\r\n".toByteArray())
        }
        out.write("Connection: close\r\n\r\n".toByteArray())

        if (isM3u8 && modifiedContentBytes != null) {
            out.write(modifiedContentBytes)
        } else {
            response.body?.byteStream()?.use { input ->
                val buffer = ByteArray(32768)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    out.write(buffer, 0, bytesRead)
                }
            }
        }
        out.flush()
    }

    private val uriRegex = Regex("""URI=["']?([^"',\s>]+)["']?""")

    private fun processM3u8(content: String, playlistUrl: String, encodedHeaders: String): String {
        val lines = content.split(Regex("""\r?\n"""))
        val builder = StringBuilder(content.length * 2)

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                builder.append("\n")
                continue
            }

            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-KEY") || trimmed.startsWith("#EXT-X-MAP") || trimmed.startsWith("#EXT-X-MEDIA")) {
                    uriRegex.find(trimmed)?.let { match ->
                        val uriValue = match.groupValues[1]
                        var resolvedUri = resolveUrl(playlistUrl, uriValue)
                        if (resolvedUri.contains("/_nepu_hls/")) {
                            val base64 = resolvedUri.substringAfterLast("/")
                            try {
                                val decoded = String(Base64.decode(base64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
                                if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
                                    resolvedUri = decoded
                                }
                            } catch (_: Exception) {}
                        }
                        val proxiedUri = getProxyUrlWithEncodedHeaders(resolvedUri, encodedHeaders)
                        builder.append(trimmed.replace(uriValue, proxiedUri))
                    } ?: builder.append(trimmed)
                } else if (!trimmed.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                    builder.append(trimmed)
                }
            } else {
                var resolvedUri = resolveUrl(playlistUrl, trimmed)
                if (resolvedUri.contains("/_nepu_hls/")) {
                    val base64 = resolvedUri.substringAfterLast("/")
                    try {
                        val decoded = String(Base64.decode(base64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
                        if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
                            resolvedUri = decoded
                        }
                    } catch (_: Exception) {}
                }
                val needsProxy = resolvedUri.contains("nepu.io") || resolvedUri.contains("/_nepu_hls/") || resolvedUri.contains("/ajax/hls")
                if (needsProxy) {
                    builder.append(getProxyUrlWithEncodedHeaders(resolvedUri, encodedHeaders))
                } else {
                    builder.append(resolvedUri)
                }
            }
            builder.append("\n")
        }

        if (content.contains("#EXTINF") && !content.contains("#EXT-X-STREAM-INF")) {
            val result = builder.toString()
            return if (!result.contains("#EXT-X-ENDLIST")) {
                result.replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n") + "#EXT-X-ENDLIST"
            } else {
                result.replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            }
        }

        return builder.toString()
    }

    private fun getProxyUrlWithEncodedHeaders(targetUrl: String, encodedHeaders: String): String {
        val encodedUrl = Base64.encodeToString(targetUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val ext = if (targetUrl.contains(".m3u8") || targetUrl.contains("mpegurl")) "playlist.m3u8" else "segment.ts"
        return "http://127.0.0.1:$port/proxy/$ext?url=$encodedUrl&headers=$encodedHeaders"
    }

    private fun resolveUrl(baseUrl: String, relativeUrl: String): String = try {
        baseUrl.toHttpUrl().resolve(relativeUrl)?.toString() ?: relativeUrl
    } catch (_: Exception) {
        relativeUrl
    }

    private fun decryptAesGcm(uB64: String, keyB64: String): String = try {
        val keyBytes = Base64.decode(keyB64, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val uBytes = Base64.decode(uB64, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

        val iv = uBytes.copyOfRange(0, 12)
        val ciphertext = uBytes.copyOfRange(12, uBytes.size)

        val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val spec = javax.crypto.spec.GCMParameterSpec(128, iv)
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey, spec)

        val decryptedBytes = cipher.doFinal(ciphertext)
        String(decryptedBytes, Charsets.UTF_8)
    } catch (e: Exception) {
        ""
    }

    private fun sendError(socket: Socket, code: Int, message: String) {
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 $code $message\r\n".toByteArray())
        out.write("Content-Type: text/plain\r\n".toByteArray())
        out.write("\r\n".toByteArray())
        out.write(message.toByteArray())
        out.flush()
    }
}
