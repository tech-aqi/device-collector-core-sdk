package com.alomagada.deviceintel

import android.content.Context
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

suspend fun DeviceIntelligenceSdk.initializeAwait(
    context: Context,
    config: DeviceIntelligenceConfig
): SdkResult = awaitCallback { initialize(context, config, it) }

suspend fun DeviceIntelligenceSdk.trackAwait(
    eventType: String,
    payload: Map<String, Any?>
): SdkResult = awaitCallback { track(eventType, payload, it) }

suspend fun DeviceIntelligenceSdk.flushAwait(): SdkResult = awaitCallback { flush(it) }

suspend fun DeviceIntelligenceSdk.detectAwait(): DeviceSnapshotResult = awaitCallback { detect(it) }

suspend fun DeviceIntelligenceSdk.isRootedAwait(): BooleanResult = awaitCallback { isRooted(it) }

suspend fun DeviceIntelligenceSdk.clearAwait(disposeOnly: Boolean = false): SdkResult {
    return awaitCallback { clear(disposeOnly, it) }
}

private suspend fun <T> awaitCallback(register: (SdkCallback<T>) -> Unit): T {
    return suspendCancellableCoroutine { continuation ->
        register(object : SdkCallback<T> {
            override fun onSuccess(result: T) {
                if (continuation.isActive) {
                    continuation.resume(result)
                }
            }

            override fun onError(error: SdkError) {
                if (continuation.isActive) {
                    continuation.resumeWithException(DeviceIntelligenceException("${error.code}: ${error.message}"))
                }
            }
        })
    }
}
