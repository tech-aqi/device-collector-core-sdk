package com.alomagada.deviceintel

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min
import kotlin.math.pow

internal class DeviceIntelligenceCore private constructor(
    private val context: Context,
    private val config: DeviceIntelligenceConfig,
    private val secureStorage: SecureStorageService,
    private val eventQueue: EventQueueRepository,
    private val detector: AndroidDeviceDetector,
    private val httpService: HttpService,
    val appUsageTracker: AppUsageTracker
) {
    private val sessionService = SessionService(context, config, secureStorage, detector, httpService)
    private val flushMutex = Mutex()

    suspend fun ensureSession(): SessionState = sessionService.ensureSession()

    suspend fun track(eventType: String, payload: Map<String, Any?>) {
        val trimmed = eventType.trim()
        require(trimmed.isNotEmpty()) { "eventType must not be empty." }
        JsonCodec.validateJsonSafe(payload)
        sessionService.ensureSession()
        eventQueue.enqueue(
            EventModel(
                eventId = UUID.randomUUID().toString(),
                eventType = trimmed,
                eventTime = Instant.now().toString(),
                payload = payload
            ),
            config.maxQueueSize
        )
    }

    suspend fun flush() {
        flushMutex.withLock {
            val batch = eventQueue.nextBatch(config.batchSize)
            if (batch.isEmpty()) {
                return
            }
            val sessionState = sessionService.ensureSession()
            val request = mapOf(
                "session_id" to sessionState.session.sessionId,
                "anonymous_id" to sessionState.anonymousId,
                "device_fingerprint_hash" to sessionState.deviceFingerprintHash,
                "device_context" to context(),
                "events" to batch.map { it.event.toJson() }
            )
            val body = JsonCodec.encode(request)
            val nonce = UUID.randomUUID().toString()
            val timestamp = (System.currentTimeMillis() / 1000L).toString()
            val signed = SignerService.sign(
                method = "POST",
                path = EVENT_BATCH_PATH,
                appKey = config.appKey,
                sessionId = sessionState.session.sessionId,
                sessionSecret = sessionState.session.sessionSecret,
                timestamp = timestamp,
                nonce = nonce,
                body = body
            )
            val headers = linkedMapOf(
                "Content-Type" to "application/json",
                "X-App-Key" to config.appKey,
                "X-Environment" to config.environment.toHeaderValue(),
                "X-Session-Timestamp" to timestamp,
                "X-Session-Nonce" to nonce,
                "X-Payload-Hash" to signed.payloadHash,
                "X-Session-Signature" to signed.signature,
                "X-SDK-Version" to SDK_VERSION
            )
            sendWithRetry(config.resolve(EVENT_BATCH_PATH), body, headers)
            eventQueue.deleteByIds(batch.map { it.event.eventId })
        }
    }

    fun detect(): Map<String, Any?> = detector.deviceSnapshot()

    fun context(): Map<String, Any?> {
        val values = detector.deviceContext().toMutableMap()
        val timing = (values["timing"] as? Map<*, *>)?.mapKeys { it.key.toString() }?.toMutableMap()
            ?: mutableMapOf<String, Any?>()
        timing["app_usage_ms"] = appUsageTracker.elapsedMs()
        values["timing"] = timing
        values["locale"] = mapOf(
            "timezone" to java.util.TimeZone.getDefault().id,
            "locale" to java.util.Locale.getDefault().toString()
        )
        return values
    }

    fun isRooted(): Boolean = detector.isRooted()

    suspend fun clear(disposeOnly: Boolean) {
        appUsageTracker.stop()
        if (!disposeOnly) {
            eventQueue.clear()
            secureStorage.clearAll()
            sessionService.clear()
        }
    }

    private fun sendWithRetry(url: String, body: String, headers: Map<String, String>) {
        var lastError: Throwable? = null
        val batch = kotlinx.coroutines.runBlocking { eventQueue.nextBatch(config.batchSize) }
        for (attempt in 0..config.maxRetry) {
            try {
                httpService.post(url, body, headers)
                return
            } catch (throwable: Throwable) {
                lastError = throwable
                if (attempt >= config.maxRetry) {
                    break
                }
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.delay(RetryPolicy(config.maxRetry).delayForAttempt(attempt))
                }
            }
        }
        kotlinx.coroutines.runBlocking { eventQueue.incrementAttempts(batch.map { it.event.eventId }) }
        throw lastError ?: DeviceIntelligenceException("Unknown batch send error.")
    }

    companion object {
        fun create(context: Context, config: DeviceIntelligenceConfig): DeviceIntelligenceCore {
            val storage = SecureStorageService(context)
            val database = EventQueueDatabase.open(context)
            val tracker = AppUsageTracker().also { it.start() }
            return DeviceIntelligenceCore(
                context = context,
                config = config,
                secureStorage = storage,
                eventQueue = EventQueueRepository(database.eventDao()),
                detector = AndroidDeviceDetector(context),
                httpService = HttpService(config.enableDebugLog),
                appUsageTracker = tracker
            )
        }
    }
}

internal class SessionService(
    private val context: Context,
    private val config: DeviceIntelligenceConfig,
    private val storage: SecureStorageService,
    private val detector: AndroidDeviceDetector,
    private val httpService: HttpService
) {
    private var cached: SessionState? = null

    fun ensureSession(): SessionState {
        val current = cached
        if (current != null && !current.session.isExpired()) {
            return current
        }
        val anonymousId = getOrCreateAnonymousId()
        val snapshot = detector.deviceSnapshot()
        val fingerprint = DeviceFingerprintService.hash(snapshot)
        val stored = storage.readSession()
        if (stored != null && !stored.isExpired()) {
            return SessionState(stored, anonymousId, fingerprint, snapshot).also { cached = it }
        }
        return refreshSession(anonymousId, snapshot, fingerprint)
    }

    fun refreshSession(
        anonymousId: String = getOrCreateAnonymousId(),
        snapshot: Map<String, Any?> = detector.deviceSnapshot(),
        fingerprint: String = DeviceFingerprintService.hash(snapshot)
    ): SessionState {
        val response = httpService.initSession(
            url = config.resolve(SESSION_INIT_PATH),
            appKey = config.appKey,
            environment = config.environment.toHeaderValue(),
            request = mapOf(
                "app_key" to config.appKey,
                "anonymous_id" to anonymousId,
                "platform" to "android",
                "application" to applicationInfo(context),
                "device_fingerprint_hash" to fingerprint,
                "device_snapshot" to snapshot
            )
        )
        storage.saveSession(response)
        return SessionState(response, anonymousId, fingerprint, snapshot).also { cached = it }
    }

    fun clear() {
        cached = null
        storage.clearSession()
    }

    private fun getOrCreateAnonymousId(): String {
        val existing = storage.readAnonymousId()
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val created = UUID.randomUUID().toString()
        storage.saveAnonymousId(created)
        return created
    }
}

internal data class SessionState(
    val session: SessionModel,
    val anonymousId: String,
    val deviceFingerprintHash: String,
    val deviceSnapshot: Map<String, Any?>
)

internal data class SessionModel(
    val sessionId: String,
    val sessionSecret: String,
    val expiresAt: String
) {
    fun isExpired(): Boolean = runCatching {
        Instant.now().isAfter(Instant.parse(expiresAt))
    }.getOrDefault(true)
}

internal data class EventModel(
    val eventId: String,
    val eventType: String,
    val eventTime: String,
    val payload: Map<String, Any?>
) {
    fun toJson(): Map<String, Any?> = mapOf(
        "event_id" to eventId,
        "event_type" to eventType,
        "event_time" to eventTime,
        "payload" to payload
    )
}

internal data class QueuedEvent(val event: EventModel, val attemptCount: Int)

internal data class SignedRequest(
    val payloadHash: String,
    val signature: String,
    val canonicalString: String
)

internal object SignerService {
    fun sign(
        method: String,
        path: String,
        appKey: String,
        sessionId: String,
        sessionSecret: String,
        timestamp: String,
        nonce: String,
        body: String
    ): SignedRequest {
        val payloadHash = sha256Hex(body.toByteArray(StandardCharsets.UTF_8))
        val canonical = listOf(
            method.uppercase(),
            path,
            appKey,
            sessionId,
            timestamp,
            nonce,
            payloadHash
        ).joinToString("\n")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sessionSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val signature = Base64.getEncoder().encodeToString(mac.doFinal(canonical.toByteArray(StandardCharsets.UTF_8)))
        return SignedRequest(payloadHash, signature, canonical)
    }
}

internal object DeviceFingerprintService {
    fun hash(snapshot: Map<String, Any?>): String {
        val copy = deepMutableMap(snapshot)
        copy.remove("local_ip")
        (copy["network"] as? MutableMap<*, *>)?.remove("local_ip")
        return sha256Hex(JsonCodec.encodeSorted(copy).toByteArray(StandardCharsets.UTF_8))
    }

    @Suppress("UNCHECKED_CAST")
    private fun deepMutableMap(value: Map<String, Any?>): MutableMap<String, Any?> {
        return value.mapValues { (_, item) ->
            when (item) {
                is Map<*, *> -> deepMutableMap(item.mapKeys { it.key.toString() })
                is List<*> -> item.map { child ->
                    if (child is Map<*, *>) deepMutableMap(child.mapKeys { it.key.toString() }) else child
                }
                else -> item
            }
        }.toMutableMap()
    }
}

internal object DebugLogService {
    private const val MAX_LOG_CHUNK_SIZE = 3_500

    fun debug(tag: String, message: String) {
        chunkMessage(message).forEachIndexed { index, chunk ->
            val prefix = if (index == 0) "" else "[${index + 1}] "
            android.util.Log.d(tag, prefix + chunk)
        }
    }

    fun chunkMessage(message: String, maxChunkSize: Int = MAX_LOG_CHUNK_SIZE): List<String> {
        require(maxChunkSize > 0) { "maxChunkSize must be positive." }
        if (message.length <= maxChunkSize) {
            return listOf(message)
        }

        val chunks = mutableListOf<String>()
        var start = 0
        while (start < message.length) {
            val end = min(start + maxChunkSize, message.length)
            chunks += message.substring(start, end)
            start = end
        }
        return chunks
    }
}

internal class HttpService(private val debug: Boolean) {
    fun initSession(url: String, appKey: String, environment: String, request: Map<String, Any?>): SessionModel {
        val body = post(
            url = url,
            body = JsonCodec.encode(request),
            headers = mapOf(
                "Content-Type" to "application/json",
                "X-App-Key" to appKey,
                "X-Environment" to environment,
                "X-SDK-Version" to SDK_VERSION
            )
        )
        val json = JSONObject(body)
        val data = json.optJSONObject("data") ?: json
        return SessionModel(
            sessionId = data.getString("session_id"),
            sessionSecret = data.getString("session_secret"),
            expiresAt = data.getString("expires_at")
        )
    }

    fun post(url: String, body: String, headers: Map<String, String>): String {
        if (debug) {
            DebugLogService.debug("DeviceIntelligence", "POST $url $body")
        }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 15_000
            doOutput = true
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (debug) {
                DebugLogService.debug("DeviceIntelligence", "POST response $code $response")
            }
            if (code !in 200..299) {
                throw DeviceIntelligenceException("HTTP $code: $response")
            }
            return response
        } finally {
            connection.disconnect()
        }
    }
}

internal class RetryPolicy(
    private val maxRetry: Int,
    private val baseDelayMs: Long = 500L,
    private val maxDelayMs: Long = 30_000L
) {
    fun delayForAttempt(attempt: Int): Long {
        val multiplier = 2.0.pow(attempt.coerceAtLeast(0)).toLong()
        return min(baseDelayMs * multiplier, maxDelayMs)
    }
}

internal class AppUsageTracker {
    private var accumulatedMs = 0L
    private var startedAtMs: Long? = null

    fun start() {
        if (startedAtMs == null) {
            startedAtMs = System.currentTimeMillis()
        }
    }

    fun stop() {
        val started = startedAtMs ?: return
        accumulatedMs += System.currentTimeMillis() - started
        startedAtMs = null
    }

    fun elapsedMs(): Long {
        val started = startedAtMs
        return if (started == null) accumulatedMs else accumulatedMs + (System.currentTimeMillis() - started)
    }
}

internal object JsonCodec {
    fun encode(value: Any?): String = writeJson(value, sortKeys = false)

    fun encodeSorted(value: Any?): String = writeJson(value, sortKeys = true)

    fun validateJsonSafe(value: Any?) {
        when (value) {
            null, is String, is Number, is Boolean -> return
            is Map<*, *> -> value.forEach { (key, child) ->
                require(key is String) { "Payload map keys must be strings." }
                validateJsonSafe(child)
            }
            is List<*> -> value.forEach { validateJsonSafe(it) }
            else -> throw IllegalArgumentException("Unsupported JSON payload value: ${value.javaClass.name}")
        }
    }

    private fun writeJson(value: Any?, sortKeys: Boolean): String {
        return when (value) {
            null -> "null"
            is String -> quote(value)
            is Boolean -> value.toString()
            is Number -> value.toString()
            is Map<*, *> -> {
                val keys = value.keys.map { it.toString() }.let { if (sortKeys) it.sorted() else it }
                keys.joinToString(prefix = "{", postfix = "}") { key ->
                    "${quote(key)}:${writeJson(value[key], sortKeys)}"
                }
            }
            is List<*> -> value.joinToString(prefix = "[", postfix = "]") { writeJson(it, sortKeys) }
            else -> value.toString()
        }
    }

    private fun quote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        value.forEach { char ->
            when (char) {
                '\\' -> builder.append("\\\\")
                '"' -> builder.append("\\\"")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (char.code < 0x20) {
                        builder.append("\\u")
                        builder.append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        builder.append(char)
                    }
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private fun applicationInfo(context: Context): Map<String, Any?> {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val longVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode.toString()
    } else {
        @Suppress("DEPRECATION")
        packageInfo.versionCode.toString()
    }
    return mapOf(
        "package_name" to context.packageName,
        "version" to (packageInfo.versionName ?: ""),
        "build_number" to longVersion
    )
}
