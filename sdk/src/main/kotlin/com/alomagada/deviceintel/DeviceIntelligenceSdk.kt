package com.alomagada.deviceintel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DeviceIntelligenceSdk {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var core: DeviceIntelligenceCore? = null
    private var userId: String? = null
    private var autoFlushJob: Job? = null
    private var lifecycleObserver: DefaultLifecycleObserver? = null

    fun initialize(
        context: Context,
        config: DeviceIntelligenceConfig,
        callback: SdkCallback<SdkResult>
    ) {
        launchCallback(callback, "initialize") {
            config.validate()
            val appContext = context.applicationContext
            if (config.autoRequestPermissions && context is Activity) {
                requestCollectorPermissions(context)
            }
            val created = withContext(Dispatchers.IO) {
                DeviceIntelligenceCore.create(appContext, config).also { it.ensureSession() }
            }
            disposeRuntimeOnly()
            core = created
            startLifecycleObserver(created, config)
            startAutoFlush(created, config)
            SdkResult.OK
        }
    }

    /**
     * Sets the user identifier to attach to every subsequent [track] call.
     *
     * Accepted formats:
     * - **UUID** — e.g. `"550e8400-e29b-41d4-a716-446655440000"`
     * - **Email** — e.g. `"user@example.com"`
     * - **Phone number** — e.g. `"+628123456789"` or `"08123456789"`
     *
     * The value is forwarded to the backend as the `user_id` field in the event payload.
     */
    fun setUserIdentifier(identifier: String) {
        val trimmed = identifier.trim()
        require(trimmed.isNotEmpty()) { "identifier must not be empty." }
        require(isValidUserIdentifier(trimmed)) {
            "identifier must be a valid UUID, email address, or phone number."
        }
        this.userId = trimmed
    }

    /** @suppress Use [setUserIdentifier] instead. */
    @Deprecated(
        message = "Use setUserIdentifier() instead.",
        replaceWith = ReplaceWith("setUserIdentifier(userId)")
    )
    fun setUserId(userId: String) = setUserIdentifier(userId)

    fun track(
        eventType: String,
        payload: Map<String, Any?>,
        callback: SdkCallback<SdkResult>
    ) {
        launchCallback(callback, "track") {
            val request = payload.toMutableMap()
            userId?.let { request["user_id"] = it }
            withContext(Dispatchers.IO) {
                requireCore().track(eventType, request)
            }
            SdkResult.OK
        }
    }

    fun flush(callback: SdkCallback<SdkResult>) {
        launchCallback(callback, "flush") {
            withContext(Dispatchers.IO) { requireCore().flush() }
            SdkResult.OK
        }
    }

    fun detect(callback: SdkCallback<DeviceSnapshotResult>) {
        launchCallback(callback, "detect") {
            DeviceSnapshotResult(withContext(Dispatchers.IO) { requireCore().detect() })
        }
    }

    fun getContext(callback: SdkCallback<DeviceContextResult>) {
        launchCallback(callback, "context") {
            DeviceContextResult(withContext(Dispatchers.IO) { requireCore().context() })
        }
    }

    fun isRooted(callback: SdkCallback<BooleanResult>) {
        launchCallback(callback, "is_rooted") {
            BooleanResult(withContext(Dispatchers.IO) { requireCore().isRooted() })
        }
    }

    @JvmOverloads
    fun clear(disposeOnly: Boolean = false, callback: SdkCallback<SdkResult>) {
        launchCallback(callback, "clear") {
            val current = core
            disposeRuntimeOnly()
            if (current != null) {
                withContext(Dispatchers.IO) { current.clear(disposeOnly) }
            }
            if (!disposeOnly) {
                userId = null
            }
            SdkResult.OK
        }
    }

    private fun requireCore(): DeviceIntelligenceCore {
        return core ?: throw DeviceIntelligenceException("DeviceIntelligenceSdk must be initialized before use.")
    }

    private fun <T> launchCallback(callback: SdkCallback<T>, code: String, block: suspend () -> T) {
        scope.launch {
            try {
                callback.onSuccess(block())
            } catch (throwable: Throwable) {
                callback.onError(SdkError.fromThrowable(code, throwable))
            }
        }
    }

    private fun startAutoFlush(core: DeviceIntelligenceCore, config: DeviceIntelligenceConfig) {
        if (!config.enableAutoFlush) {
            return
        }
        autoFlushJob = scope.launch {
            while (true) {
                delay(config.flushIntervalMs)
                runCatching { withContext(Dispatchers.IO) { core.flush() } }
            }
        }
    }

    private fun startLifecycleObserver(core: DeviceIntelligenceCore, config: DeviceIntelligenceConfig) {
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                core.appUsageTracker.start()
                if (config.enableAutoFlush) {
                    scope.launch { runCatching { withContext(Dispatchers.IO) { core.flush() } } }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                core.appUsageTracker.stop()
                scope.launch { runCatching { withContext(Dispatchers.IO) { core.flush() } } }
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
        lifecycleObserver = observer
    }

    private fun disposeRuntimeOnly() {
        autoFlushJob?.cancel()
        autoFlushJob = null
        lifecycleObserver?.let { ProcessLifecycleOwner.get().lifecycle.removeObserver(it) }
        lifecycleObserver = null
    }

    private fun requestCollectorPermissions(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        val permissions = listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ACCESS_FINE_LOCATION
        ).filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, permissions.toTypedArray(), 9071)
        }
    }

    /**
     * Returns true if [value] is a valid UUID, email address, or phone number.
     *
     * - UUID  : standard 8-4-4-4-12 hex format (any version/variant).
     * - Email : must contain exactly one `@` with a non-empty domain and TLD.
     * - Phone : optional leading `+`, 7–15 digits (covers E.164 and local formats).
     */
    private fun isValidUserIdentifier(value: String): Boolean {
        val uuid = Regex(
            """^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"""
        )
        val email = Regex("""^[^@\s]+@[^@\s]+\.[^@\s]+$""")
        val phone = Regex("""^\+?[0-9]{7,15}$""")
        return uuid.matches(value) || email.matches(value) || phone.matches(value)
    }
}
