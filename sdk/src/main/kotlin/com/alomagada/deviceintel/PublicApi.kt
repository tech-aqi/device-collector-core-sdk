package com.alomagada.deviceintel

import java.util.concurrent.TimeUnit

enum class DeviceIntelligenceEnvironment {
    PRODUCTION,
    SANDBOX,
    LOCAL
}

class DeviceIntelligenceConfig private constructor(
    val appKey: String,
    val environment: DeviceIntelligenceEnvironment,
    val endpointOverride: String?,
    val batchSize: Int,
    val flushIntervalMs: Long,
    val maxRetry: Int,
    val maxQueueSize: Int,
    val enableAutoFlush: Boolean,
    val enableDebugLog: Boolean,
    val autoRequestPermissions: Boolean
) {
    fun resolve(path: String): String {
        val base = (endpointOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: when (environment) {
                DeviceIntelligenceEnvironment.PRODUCTION -> PRODUCTION_ENDPOINT
                DeviceIntelligenceEnvironment.SANDBOX -> SANDBOX_ENDPOINT
                DeviceIntelligenceEnvironment.LOCAL -> LOCAL_ENDPOINT
            }).trimEnd('/')
        val normalizedPath = path.trimStart('/')
        return "$base/$normalizedPath"
    }

    fun validate() {
        require(appKey.trim().isNotEmpty()) { "appKey must not be empty." }
        require(batchSize > 0) { "batchSize must be positive." }
        require(flushIntervalMs > 0) { "flushIntervalMs must be positive." }
        require(maxRetry >= 0) { "maxRetry must be zero or more." }
        require(maxQueueSize > 0) { "maxQueueSize must be positive." }
        require(resolve("").startsWith("http://") || resolve("").startsWith("https://")) {
            "endpoint must be an absolute HTTP URI."
        }
    }

    class Builder(private val appKey: String) {
        private var environment: DeviceIntelligenceEnvironment = DeviceIntelligenceEnvironment.PRODUCTION
        private var endpointOverride: String? = null
        private var batchSize: Int = 20
        private var flushIntervalMs: Long = TimeUnit.SECONDS.toMillis(30)
        private var maxRetry: Int = 3
        private var maxQueueSize: Int = 1000
        private var enableAutoFlush: Boolean = true
        private var enableDebugLog: Boolean = false
        private var autoRequestPermissions: Boolean = false

        fun setEnvironment(environment: DeviceIntelligenceEnvironment): Builder = apply {
            this.environment = environment
        }

        fun setEndpointOverride(endpointOverride: String?): Builder = apply {
            this.endpointOverride = endpointOverride
        }

        fun setBatchSize(batchSize: Int): Builder = apply {
            this.batchSize = batchSize
        }

        fun setFlushIntervalMs(flushIntervalMs: Long): Builder = apply {
            this.flushIntervalMs = flushIntervalMs
        }

        fun setMaxRetry(maxRetry: Int): Builder = apply {
            this.maxRetry = maxRetry
        }

        fun setMaxQueueSize(maxQueueSize: Int): Builder = apply {
            this.maxQueueSize = maxQueueSize
        }

        fun setEnableAutoFlush(enableAutoFlush: Boolean): Builder = apply {
            this.enableAutoFlush = enableAutoFlush
        }

        fun setEnableDebugLog(enableDebugLog: Boolean): Builder = apply {
            this.enableDebugLog = enableDebugLog
        }

        fun setAutoRequestPermissions(autoRequestPermissions: Boolean): Builder = apply {
            this.autoRequestPermissions = autoRequestPermissions
        }

        fun build(): DeviceIntelligenceConfig {
            return DeviceIntelligenceConfig(
                appKey = appKey,
                environment = environment,
                endpointOverride = endpointOverride,
                batchSize = batchSize,
                flushIntervalMs = flushIntervalMs,
                maxRetry = maxRetry,
                maxQueueSize = maxQueueSize,
                enableAutoFlush = enableAutoFlush,
                enableDebugLog = enableDebugLog,
                autoRequestPermissions = autoRequestPermissions
            ).also { it.validate() }
        }
    }

    companion object {
        const val PRODUCTION_ENDPOINT = "https://api.deviceintelligence.com"
        const val SANDBOX_ENDPOINT = "https://dev-api.deviceintelligence.com"
        const val LOCAL_ENDPOINT = "http://localhost:8080"
    }
}

interface SdkCallback<T> {
    fun onSuccess(result: T)
    fun onError(error: SdkError)
}

class SdkResult(val success: Boolean, val message: String) {
    companion object {
        @JvmField
        val OK = SdkResult(true, "OK")
    }
}

class BooleanResult(val value: Boolean)

class DeviceSnapshotResult(private val values: Map<String, Any?>) {
    fun getValues(): Map<String, Any?> = values
}

class DeviceContextResult(private val values: Map<String, Any?>) {
    fun getValues(): Map<String, Any?> = values
}

class SdkError(
    val code: String,
    val message: String,
    val causeClassName: String?
) {
    constructor(code: String, message: String) : this(code, message, null)

    companion object {
        internal fun fromThrowable(code: String, throwable: Throwable): SdkError {
            return SdkError(code, throwable.message ?: throwable.javaClass.simpleName, throwable.javaClass.name)
        }
    }
}

open class DeviceIntelligenceException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal const val SDK_VERSION = "1.0.0"
internal const val SESSION_INIT_PATH = "api/session/init"
internal const val EVENT_BATCH_PATH = "api/events/batch"

/**
 * Maps [DeviceIntelligenceEnvironment] to the value expected by the backend
 * `X-Environment` header. LOCAL is treated as sandbox on the backend.
 */
internal fun DeviceIntelligenceEnvironment.toHeaderValue(): String = when (this) {
    DeviceIntelligenceEnvironment.PRODUCTION -> "production"
    DeviceIntelligenceEnvironment.SANDBOX -> "sandbox"
    DeviceIntelligenceEnvironment.LOCAL -> "sandbox"
}
