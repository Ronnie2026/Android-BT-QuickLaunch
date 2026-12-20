package com.benbenyu.btquicklaunch

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject

/**
 * Cloud speech client supporting both Volcengine Doubao Speech (Seed-ASR 2.0 WebSocket &
 * Seed-TTS 2.0 HTTP) and OpenAI-compatible (/v1/audio/transcriptions, /v1/audio/speech) APIs.
 */
internal object CloudSpeechClient {
  private const val CONNECT_TIMEOUT_MS = 10_000
  private const val READ_TIMEOUT_MS = 30_000
  private const val MAX_WS_FRAME_BYTES = 4 * 1024 * 1024

  fun pcm16ToWav(pcm: ByteArray, sampleRate: Int = 16_000, channels: Int = 1): ByteArray {
    val byteRate = sampleRate * channels * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
      put("RIFF".toByteArray(StandardCharsets.US_ASCII))
      putInt(36 + pcm.size)
      put("WAVE".toByteArray(StandardCharsets.US_ASCII))
      put("fmt ".toByteArray(StandardCharsets.US_ASCII))
      putInt(16)
      putShort(1)
      putShort(channels.toShort())
      putInt(sampleRate)
      putInt(byteRate)
      putShort((channels * 2).toShort())
      putShort(16)
      put("data".toByteArray(StandardCharsets.US_ASCII))
      putInt(pcm.size)
    }.array()
    return ByteArrayOutputStream(44 + pcm.size).apply {
      write(header)
      write(pcm)
    }.toByteArray()
  }

  @Throws(Exception::class)
  fun transcribePcm(
    endpoint: String,
    apiKey: String,
    model: String,
    pcm16: ByteArray
  ): String {
    require(endpoint.isNotBlank()) { "请先配置云端 ASR 接口地址" }
    require(apiKey.isNotBlank()) { "请先配置云端 ASR API Key" }
    if (endpoint.contains("openspeech.bytedance.com", ignoreCase = true)) {
      val resId = if (model.isBlank() || model == "whisper-1") "volc.seedasr.sauc.duration" else model
      return transcribeVolcSauc(endpoint, apiKey, resId, pcm16)
    }
    val wav = pcm16ToWav(pcm16, 16_000, 1)
    return transcribeOpenAiWav(endpoint, apiKey, model, wav)
  }

  fun supportsStreamingVolcTts(endpoint: String): Boolean {
    return endpoint.contains("openspeech.bytedance.com", ignoreCase = true)
  }

  @Throws(Exception::class)
  fun streamVolcPcm(
    endpoint: String,
    apiKey: String,
    model: String,
    voice: String,
    text: String,
    sampleRate: Int = 24_000,
    isCancelled: () -> Boolean,
    onChunk: (ByteArray) -> Unit
  ): Boolean {
    if (endpoint.isBlank() || apiKey.isBlank() || text.isBlank()) return false
    val resId = if (model.isBlank() || model == "tts-1") "seed-tts-2.0" else model
    val speaker = if (voice.isBlank() || voice == "alloy") "zh_female_vv_uranus_bigtts" else voice

    val payload = JSONObject()
      .put("user", JSONObject().put("uid", "btquicklaunch"))
      .put(
        "req_params",
        JSONObject()
          .put("text", text)
          .put("speaker", speaker)
          .put("audio_params", JSONObject().put("format", "pcm").put("sample_rate", sampleRate))
      )

    val conn = DirectNet.openConnection(endpoint).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      requestMethod = "POST"
      doOutput = true
      setRequestProperty("Content-Type", "application/json; charset=UTF-8")
      setRequestProperty("X-Api-Key", apiKey)
      setRequestProperty("X-Api-Resource-Id", resId)
    }

    var gotAudio = false
    try {
      conn.outputStream.use { os ->
        os.write(payload.toString().toByteArray(StandardCharsets.UTF_8))
      }
      if (isCancelled()) return false
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        throw IOException("火山流式 TTS 错误 ($code): $err")
      }
      conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { br ->
        while (!isCancelled()) {
          val line = br.readLine() ?: break
          val trimmed = line.trim()
          if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue
          val obj = JSONObject(trimmed)
          val respCode = obj.optInt("code", 0)
          if (respCode != 0 && respCode != 20000000) {
            throw IOException("火山流式 TTS 合成失败 ($respCode): ${obj.optString("message")}")
          }
          val b64 = obj.optString("data", "")
          if (b64.isNotEmpty()) {
            val pcm = Base64.decode(b64, Base64.DEFAULT)
            if (pcm.isNotEmpty()) {
              gotAudio = true
              onChunk(pcm)
            }
          }
          if (respCode == 20000000) break
        }
      }
      return gotAudio && !isCancelled()
    } finally {
      conn.disconnect()
    }
  }

  @Throws(Exception::class)
  fun synthesizeToFile(
    endpoint: String,
    apiKey: String,
    model: String,
    voice: String,
    text: String,
    outFile: File
  ): Boolean {
    if (endpoint.isBlank() || apiKey.isBlank() || text.isBlank()) return false
    if (endpoint.contains("openspeech.bytedance.com", ignoreCase = true)) {
      val resId = if (model.isBlank() || model == "tts-1") "seed-tts-2.0" else model
      val speaker = if (voice.isBlank() || voice == "alloy") "zh_female_vv_uranus_bigtts" else voice
      return synthesizeVolcV3(endpoint, apiKey, resId, speaker, text, outFile)
    }
    return synthesizeOpenAi(endpoint, apiKey, model, voice, text, outFile)
  }

  // ---- Volcengine Doubao Seed-ASR 2.0 (Binary WebSocket) ----

  class LiveAsr(endpoint: String, key: String, model: String) {
    // Capture is limited to ten seconds. Never block AudioRecord on network I/O.
    private val frames = java.util.concurrent.LinkedBlockingQueue<Pair<ByteArray, Boolean>>()
    private val task = java.util.concurrent.FutureTask {
      val resource = if (model.isBlank() || model == "whisper-1") "volc.seedasr.sauc.duration" else model
      transcribeVolcSauc(endpoint, key, resource, byteArrayOf()) { frames.take() }
    }
    init { Thread(task, "va-asr-upload").apply { isDaemon = true; start() } }
    fun send(bytes: ByteArray, last: Boolean) { frames.add(bytes to last) }
    fun finish(): String = task.get()
    fun cancel() { task.cancel(true) }
  }

  private fun transcribeVolcSauc(
    endpoint: String,
    apiKey: String,
    resourceId: String,
    pcm16: ByteArray,
    nextFrame: (() -> Pair<ByteArray, Boolean>)? = null
  ): String {
    val wsUrl = endpoint
      .replaceFirst(Regex("^https://", RegexOption.IGNORE_CASE), "wss://")
      .replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "ws://")
    val uri = URI(wsUrl)
    val host = uri.host ?: "openspeech.bytedance.com"
    val port = if (uri.port > 0) uri.port else 443
    val path = if (uri.rawPath.isNullOrEmpty()) "/api/v3/sauc/bigmodel_nostream" else uri.rawPath

    val rawSocket = DirectNet.createDirectSocket()
    val socket: SSLSocket
    try {
      rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
      socket = ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(rawSocket, host, port, true) as SSLSocket).apply {
        soTimeout = READ_TIMEOUT_MS
        startHandshake()
      }
    } catch (e: Exception) {
      try { rawSocket.close() } catch (_: Throwable) {}
      throw e
    }

    try {
      val out = socket.outputStream
      val inp = DataInputStream(BufferedInputStream(socket.inputStream))

      val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
      val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
      val handshake = buildString {
        append("GET ").append(path).append(" HTTP/1.1\r\n")
        append("Host: ").append(host).append("\r\n")
        append("Upgrade: websocket\r\n")
        append("Connection: Upgrade\r\n")
        append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
        append("Sec-WebSocket-Version: 13\r\n")
        append("X-Api-Key: ").append(apiKey).append("\r\n")
        append("X-Api-Resource-Id: ").append(resourceId).append("\r\n")
        append("X-Api-Connect-Id: ").append(UUID.randomUUID().toString()).append("\r\n\r\n")
      }
      out.write(handshake.toByteArray(StandardCharsets.UTF_8))
      out.flush()

      val statusLine = readHttpLine(inp)
      if (!statusLine.contains("101")) {
        val errBody = readRemainingHeadersAndBody(inp)
        throw IOException("火山流式 ASR 握手失败 ($statusLine): $errBody")
      }
      while (true) {
        val line = readHttpLine(inp)
        if (line.isEmpty()) break
      }

      // 1. Send initial config frame (gzipped JSON)
      val cfgJson = JSONObject()
        .put("user", JSONObject().put("uid", "btquicklaunch"))
        .put(
          "audio",
          JSONObject()
            .put("format", "pcm")
            .put("codec", "raw")
            .put("rate", 16000)
            .put("bits", 16)
            .put("channel", 1)
        )
        .put(
          "request",
          JSONObject()
            .put("model_name", "bigmodel")
            .put("enable_itn", true)
            .put("enable_punc", true)
        )
        .toString()
      val gzCfg = gzip(cfgJson.toByteArray(StandardCharsets.UTF_8))
      val initFrame = ByteBuffer.allocate(8 + gzCfg.size).order(ByteOrder.BIG_ENDIAN).apply {
        put(0x11)
        put(0x10)
        put(0x11)
        put(0x00)
        putInt(gzCfg.size)
        put(gzCfg)
      }.array()
      sendWsBinaryFrame(out, initFrame)

      // 2. Stream PCM in 6400-byte (~200ms) chunks, marking final chunk with 0x22
      val chunkSize = 6400
      var offset = 0
      while (nextFrame != null || offset < pcm16.size) {
        val frame = nextFrame?.invoke()
        val source = frame?.first ?: pcm16
        val start = if (frame == null) offset else 0
        val len = minOf(chunkSize, source.size - start)
        val isLast = frame?.second ?: (offset + len >= pcm16.size)
        require(frame == null || len == source.size)
        val msgTypeAndFlags: Byte = if (isLast) 0x22 else 0x20
        val audioFrame = ByteBuffer.allocate(8 + len).order(ByteOrder.BIG_ENDIAN).apply {
          put(0x11)
          put(msgTypeAndFlags)
          put(0x00)
          put(0x00)
          putInt(len)
          put(source, start, len)
        }.array()
        sendWsBinaryFrame(out, audioFrame)
        if (isLast) break
        offset += len
      }
      out.flush()

      // 3. Read server frames until final result or close
      var finalText = ""
      while (true) {
        val wsPayload = readWsFrame(inp) ?: throw IOException("ASR closed before final result")
        if (wsPayload.size < 8) continue
        val msgType = (wsPayload[1].toInt() ushr 4) and 0x0f
        val flags = wsPayload[1].toInt() and 0x0f
        val compression = wsPayload[2].toInt() and 0x0f

        if (msgType == 0x0f) { // Error frame
          val errStr = if (wsPayload.size >= 12) {
            val errSize = ByteBuffer.wrap(wsPayload, 8, 4).order(ByteOrder.BIG_ENDIAN).int
            val safeLen = maxOf(0, minOf(errSize, wsPayload.size - 12))
            String(wsPayload, 12, safeLen, StandardCharsets.UTF_8)
          } else {
            "code=${ByteBuffer.wrap(wsPayload, 4, 4).order(ByteOrder.BIG_ENDIAN).int}"
          }
          throw IOException("火山 ASR 错误: $errStr")
        }

        if (msgType == 0x09) { // Full server response
          val sizeOffset = if (flags == 1 || flags == 3) 8 else 4
          if (wsPayload.size < sizeOffset + 4) continue
          val pSize = ByteBuffer.wrap(wsPayload, sizeOffset, 4).order(ByteOrder.BIG_ENDIAN).int
          val dataStart = sizeOffset + 4
          if (pSize < 0 || wsPayload.size < dataStart + pSize) continue
          var rawJson = wsPayload.copyOfRange(dataStart, dataStart + pSize)
          if (compression == 1) rawJson = gunzip(rawJson)
          val json = JSONObject(String(rawJson, StandardCharsets.UTF_8))
          val text = json.optJSONObject("result")?.optString("text", "")?.trim().orEmpty()
          if (text.isNotEmpty()) finalText = text
          if (flags == 3 || flags == 2) break // Last package
        }
      }
      return finalText
    } finally {
      try { socket.close() } catch (_: Throwable) {}
    }
  }

  // ---- Volcengine Doubao Seed-TTS 2.0 (HTTP Unidirectional) ----

  @Throws(Exception::class)
  private fun synthesizeVolcV3(
    endpoint: String,
    apiKey: String,
    resourceId: String,
    speaker: String,
    text: String,
    outFile: File
  ): Boolean {
    val payload = JSONObject()
      .put("user", JSONObject().put("uid", "btquicklaunch"))
      .put(
        "req_params",
        JSONObject()
          .put("text", text)
          .put("speaker", speaker)
          .put("audio_params", JSONObject().put("format", "mp3").put("sample_rate", 24000))
      )

    val conn = DirectNet.openConnection(endpoint).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      requestMethod = "POST"
      doOutput = true
      setRequestProperty("Content-Type", "application/json; charset=UTF-8")
      setRequestProperty("X-Api-Key", apiKey)
      setRequestProperty("X-Api-Resource-Id", resourceId)
    }

    try {
      conn.outputStream.use { os ->
        os.write(payload.toString().toByteArray(StandardCharsets.UTF_8))
      }
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        throw IOException("火山 TTS 错误 ($code): $err")
      }
      val audioOut = ByteArrayOutputStream()
      conn.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
        for (line in lines) {
          val trimmed = line.trim()
          if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue
          val obj = JSONObject(trimmed)
          val respCode = obj.optInt("code", 0)
          if (respCode != 0 && respCode != 20000000) {
            throw IOException("火山 TTS 合成失败 ($respCode): ${obj.optString("message")}")
          }
          val b64 = obj.optString("data", "")
          if (b64.isNotEmpty()) {
            audioOut.write(Base64.decode(b64, Base64.DEFAULT))
          }
          if (respCode == 20000000) break
        }
      }
      val bytes = audioOut.toByteArray()
      if (bytes.isEmpty()) return false
      FileOutputStream(outFile).use { it.write(bytes) }
      return true
    } finally {
      conn.disconnect()
    }
  }

  // ---- OpenAI-compatible Fallbacks ----

  @Throws(Exception::class)
  private fun transcribeOpenAiWav(
    endpoint: String,
    apiKey: String,
    model: String,
    wavBytes: ByteArray
  ): String {
    val boundary = "----BtQuickLaunchAsr${System.currentTimeMillis()}"
    val conn = DirectNet.openConnection(endpoint).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      requestMethod = "POST"
      doOutput = true
      setRequestProperty("Authorization", "Bearer $apiKey")
      setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
    }
    try {
      conn.outputStream.use { out ->
        fun writeField(name: String, value: String) {
          val part = "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
          out.write(part.toByteArray(StandardCharsets.UTF_8))
        }
        writeField("model", model)
        writeField("language", "zh")
        writeField("response_format", "json")
        val hdr = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n"
        out.write(hdr.toByteArray(StandardCharsets.UTF_8))
        out.write(wavBytes)
        out.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
      }
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
      if (code !in 200..299) throw IOException("云端 ASR 错误 ($code): $body")
      val trimmed = body.trim()
      return if (trimmed.startsWith("{")) JSONObject(trimmed).optString("text", "").trim() else trimmed
    } finally {
      conn.disconnect()
    }
  }

  @Throws(Exception::class)
  private fun synthesizeOpenAi(
    endpoint: String,
    apiKey: String,
    model: String,
    voice: String,
    text: String,
    outFile: File
  ): Boolean {
    val payload = JSONObject()
      .put("model", model)
      .put("input", text)
      .put("voice", voice)
      .put("response_format", "mp3")
    val conn = DirectNet.openConnection(endpoint).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      requestMethod = "POST"
      doOutput = true
      setRequestProperty("Authorization", "Bearer $apiKey")
      setRequestProperty("Content-Type", "application/json; charset=UTF-8")
    }
    try {
      conn.outputStream.use { it.write(payload.toString().toByteArray(StandardCharsets.UTF_8)) }
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        throw IOException("云端 TTS 错误 ($code): $err")
      }
      conn.inputStream.use { inp -> FileOutputStream(outFile).use { inp.copyTo(it) } }
      return outFile.length() > 0
    } finally {
      conn.disconnect()
    }
  }

  // ---- Minimal RFC6455 & Gzip Helpers ----

  private fun sendWsBinaryFrame(out: OutputStream, payload: ByteArray) {
    val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
    out.write(0x82) // FIN + Binary
    when {
      payload.size < 126 -> out.write(0x80 or payload.size)
      payload.size < 65536 -> {
        out.write(0x80 or 126)
        out.write((payload.size ushr 8) and 0xff)
        out.write(payload.size and 0xff)
      }
      else -> {
        out.write(0x80 or 127)
        val len = payload.size.toLong()
        for (shift in 56 downTo 0 step 8) out.write(((len ushr shift) and 0xff).toInt())
      }
    }
    out.write(mask)
    val masked = ByteArray(payload.size)
    for (i in payload.indices) masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
    out.write(masked)
  }

  private fun readWsFrame(inp: DataInputStream): ByteArray? {
    var fragmentBuf: ByteArrayOutputStream? = null
    while (true) {
      val b0 = try { inp.readUnsignedByte() } catch (_: Exception) { return null }
      val b1 = inp.readUnsignedByte()
      val fin = (b0 and 0x80) != 0
      val opcode = b0 and 0x0f
      val masked = (b1 and 0x80) != 0
      var len = (b1 and 0x7f).toLong()
      if (len == 126L) len = inp.readUnsignedShort().toLong()
      else if (len == 127L) len = inp.readLong()
      if (len < 0 || len > MAX_WS_FRAME_BYTES) {
        throw IOException("WebSocket 帧大小异常: $len")
      }
      val mask = if (masked) ByteArray(4).also { inp.readFully(it) } else null
      val data = ByteArray(len.toInt())
      if (data.isNotEmpty()) inp.readFully(data)
      if (mask != null) {
        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
      }
      if (opcode == 0x08) return null // Close
      if (opcode == 0x09 || opcode == 0x0a) continue // Ping / Pong
      if (!fin) {
        val buf = fragmentBuf ?: ByteArrayOutputStream().also { fragmentBuf = it }
        if (buf.size() + data.size > MAX_WS_FRAME_BYTES) {
          throw IOException("WebSocket 分片消息过大")
        }
        buf.write(data)
        continue
      }
      val buf = fragmentBuf
      if (buf != null) {
        if (buf.size() + data.size > MAX_WS_FRAME_BYTES) {
          throw IOException("WebSocket 分片消息过大")
        }
        buf.write(data)
        return buf.toByteArray()
      }
      return data
    }
  }

  private fun readHttpLine(inp: InputStream): String {
    val sb = StringBuilder()
    while (true) {
      val b = inp.read()
      if (b == -1 || b == '\n'.code) break
      if (b != '\r'.code) sb.append(b.toChar())
    }
    return sb.toString()
  }

  private fun readRemainingHeadersAndBody(inp: InputStream): String {
    val sb = StringBuilder()
    while (true) {
      val line = readHttpLine(inp)
      if (line.isEmpty()) break
      if (line.startsWith("{") || line.contains("error", ignoreCase = true)) sb.append(line)
    }
    return sb.toString()
  }

  private fun gzip(data: ByteArray): ByteArray {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(data) }
    return bos.toByteArray()
  }

  private fun gunzip(data: ByteArray): ByteArray {
    return GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
  }
}
