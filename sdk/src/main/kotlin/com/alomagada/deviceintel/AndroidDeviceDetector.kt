package com.alomagada.deviceintel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Locale

internal class AndroidDeviceDetector(private val context: Context) {
    private var cachedSystemProperties: Map<String, Any?>? = null

    fun deviceSnapshot(): Map<String, Any?> = linkedMapOf(
        "application" to applicationInfo(),
        "identifiers" to identifiers(),
        "hardware" to hardwareInfo(),
        "os" to osInfo(includeSystemProperties = true),
        "security" to securityInfo(),
        "network" to networkInfo(),
        "location" to locationInfo(),
        "sim" to simInfo(),
        "call" to callInfo(),
        "timing" to timingInfo()
    )

    fun deviceContext(): Map<String, Any?> = linkedMapOf(
        "timing" to timingInfo(),
        "network" to networkInfo(),
        "location" to locationInfo(),
        "security" to securityInfo(),
        "sim" to simInfo(),
        "call" to callInfo()
    )

    fun isRooted(): Boolean {
        val paths = arrayOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su"
        )
        if (paths.any { File(it).exists() }) {
            return true
        }
        return Build.TAGS?.contains("test-keys") == true
    }

    private fun applicationInfo(): Map<String, Any?> = linkedMapOf(
        "package_name" to context.packageName,
        "cert_sha256" to signingCertificateSha256()
    )

    private fun identifiers(): Map<String, Any?> {
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        return linkedMapOf("device_id" to id, "android_id" to id)
    }

    private fun hardwareInfo(): Map<String, Any?> = linkedMapOf(
        "brand" to Build.BRAND.orEmpty(),
        "manufacturer" to Build.MANUFACTURER.orEmpty(),
        "model" to Build.MODEL.orEmpty(),
        "device_name" to Build.DEVICE.orEmpty()
    )

    private fun osInfo(includeSystemProperties: Boolean): Map<String, Any?> {
        val values = linkedMapOf<String, Any?>(
            "version" to Build.VERSION.RELEASE.orEmpty(),
            "sdk_int" to Build.VERSION.SDK_INT
        )
        if (includeSystemProperties) {
            values["system_properties"] = relevantSystemProperties()
        }
        return values
    }

    private fun securityInfo(): Map<String, Any?> = linkedMapOf(
        "is_rooted" to isRooted(),
        "is_emulator" to isEmulator()
    )

    private fun networkInfo(): Map<String, Any?> = linkedMapOf(
        "type" to networkType(),
        "local_ip" to localIp(),
        "vpn_active" to isVpnActive(),
        "proxy_enabled" to isProxyEnabled()
    )

    private fun locationInfo(): Map<String, Any?> {
        val mockProviders = mutableListOf<String>()
        val legacyMockEnabled = isLegacyMockLocationEnabled()
        var fakeGpsDetected = Build.VERSION.SDK_INT <= Build.VERSION_CODES.M && legacyMockEnabled
        val values = linkedMapOf<String, Any?>(
            "legacy_mock_location_enabled" to legacyMockEnabled,
            "mock_providers" to mockProviders
        )
        if (!hasLocationPermission()) {
            values["fake_gps_detected"] = fakeGpsDetected
            values["status"] = if (fakeGpsDetected) "detected" else "permission_denied"
            return values
        }
        try {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val providers = manager?.getProviders(true).orEmpty()
            if (providers.isEmpty()) {
                values["fake_gps_detected"] = fakeGpsDetected
                values["status"] = if (fakeGpsDetected) "detected" else "unavailable"
                return values
            }
            providers.forEach { provider ->
                runCatching {
                    val location = manager?.getLastKnownLocation(provider)
                    if (location != null && isMockLocation(location)) {
                        fakeGpsDetected = true
                        mockProviders.add(provider)
                    }
                }
            }
        } catch (security: SecurityException) {
            values["fake_gps_detected"] = fakeGpsDetected
            values["status"] = if (fakeGpsDetected) "detected" else "permission_denied"
            return values
        } catch (_: Exception) {
            values["fake_gps_detected"] = fakeGpsDetected
            values["status"] = if (fakeGpsDetected) "detected" else "UNKNOWN"
            return values
        }
        values["fake_gps_detected"] = fakeGpsDetected
        values["status"] = if (fakeGpsDetected) "detected" else "not_detected"
        return values
    }

    private fun simInfo(): Map<String, Any?> = linkedMapOf(
        "detected" to isSimCardDetected(),
        "state" to simState(),
        "name" to simOperatorName(),
        "slots" to simCards()
    )

    private fun callInfo(): Map<String, Any?> = linkedMapOf(
        "during_call" to isDuringCall(),
        "state" to callState()
    )

    private fun timingInfo(): Map<String, Any?> = linkedMapOf(
        "device_uptime_ms" to SystemClock.elapsedRealtime()
    )

    private fun signingCertificateSha256(): String {
        return runCatching {
            val packageManager = context.packageManager
            val cert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (cert == null) "" else sha256Hex(cert)
        }.getOrDefault("")
    }

    private fun relevantSystemProperties(): Map<String, Any?> {
        cachedSystemProperties?.let { return it }
        val values = linkedMapOf<String, Any?>()
        var process: Process? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("getprop"))
            BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                lines.mapNotNull { parsePropertyLine(it) }
                    .filter { isRelevantSystemProperty(it.first) }
                    .forEach { values[it.first] = it.second }
            }
            process.waitFor()
        } catch (_: Exception) {
            return values
        } finally {
            process?.destroy()
        }
        cachedSystemProperties = values
        return values
    }

    private fun parsePropertyLine(line: String): Pair<String, String>? {
        val keyStart = line.indexOf('[')
        val keyEnd = line.indexOf(']')
        val valueStart = line.indexOf('[', keyEnd + 1)
        val valueEnd = line.lastIndexOf(']')
        if (keyStart != 0 || keyEnd <= keyStart || valueStart <= keyEnd || valueEnd <= valueStart) {
            return null
        }
        val key = line.substring(keyStart + 1, keyEnd)
        val value = line.substring(valueStart + 1, valueEnd)
        if (key.isEmpty() || value.isEmpty() || isSensitiveSystemProperty(key)) {
            return null
        }
        return key to value
    }

    private fun isRelevantSystemProperty(key: String): Boolean {
        val normalized = key.lowercase(Locale.US)
        return normalized.startsWith("ro.") || normalized.startsWith("vendor.")
    }

    private fun isSensitiveSystemProperty(key: String): Boolean {
        val normalized = key.lowercase(Locale.US)
        return listOf("serial", "imei", "imsi", "iccid", "meid", "msisdn", "subscriber", "phone_number", "sim.operator.numeric", "ril.")
            .any { normalized.contains(it) }
    }

    private fun isEmulator(): Boolean {
        return Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.startsWith("UNKNOWN") ||
            Build.MODEL.contains("google_sdk") ||
            Build.MODEL.contains("Emulator") ||
            Build.MODEL.contains("Android SDK built for x86") ||
            Build.MANUFACTURER.contains("Genymotion") ||
            (Build.BRAND.startsWith("generic") && Build.DEVICE.startsWith("generic")) ||
            Build.PRODUCT == "google_sdk"
    }

    private fun isVpnActive(): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(false)

    private fun isProxyEnabled(): Boolean {
        val host = System.getProperty("http.proxyHost")
        val port = System.getProperty("http.proxyPort")
        return !host.isNullOrEmpty() && !port.isNullOrEmpty()
    }

    private fun networkType(): String = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "UNKNOWN"
        val network = manager.activeNetwork ?: return "none"
        val capabilities = manager.getNetworkCapabilities(network) ?: return "UNKNOWN"
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "UNKNOWN"
        }
    }.getOrDefault("UNKNOWN")

    private fun localIp(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress.orEmpty()
    }.getOrDefault("")

    private fun hasLocationPermission(): Boolean {
        return hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    private fun isMockLocation(location: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
    }

    private fun isLegacyMockLocationEnabled(): Boolean = runCatching {
        Settings.Secure.getString(context.contentResolver, "mock_location")?.let { it != "0" } == true
    }.getOrDefault(false)

    private fun isSimCardDetected(): Boolean {
        return simState() in setOf(
            "ready",
            "pin_required",
            "puk_required",
            "network_locked",
            "not_ready",
            "card_io_error",
            "card_restricted"
        )
    }

    private fun simState(): String = runCatching {
        val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return "UNKNOWN"
        when (manager.simState) {
            TelephonyManager.SIM_STATE_ABSENT -> "absent"
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> "pin_required"
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "puk_required"
            TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "network_locked"
            TelephonyManager.SIM_STATE_READY -> "ready"
            TelephonyManager.SIM_STATE_NOT_READY -> "not_ready"
            TelephonyManager.SIM_STATE_PERM_DISABLED -> "perm_disabled"
            TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "card_io_error"
            TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "card_restricted"
            else -> "UNKNOWN"
        }
    }.getOrDefault("UNKNOWN")

    private fun simOperatorName(): String {
        simCards().firstOrNull { !it["carrier_name"].toString().isBlank() }?.let {
            return it["carrier_name"].toString()
        }
        return runCatching {
            val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            manager?.simOperatorName.orEmpty()
        }.getOrDefault("")
    }

    private fun simCards(): List<Map<String, Any?>> {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            return emptyList()
        }
        return runCatching {
            val manager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return emptyList()
            @Suppress("MissingPermission")
            manager.activeSubscriptionInfoList.orEmpty().map { subscription: SubscriptionInfo ->
                linkedMapOf(
                    "slot_index" to subscription.simSlotIndex,
                    "carrier_name" to (subscription.carrierName?.toString() ?: "UNKNOWN"),
                    "display_name" to (subscription.displayName?.toString() ?: "UNKNOWN"),
                    "country_iso" to (subscription.countryIso ?: "UNKNOWN")
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun isDuringCall(): Boolean = callState() == "OFFHOOK"

    private fun callState(): String {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            return "UNKNOWN"
        }
        return runCatching {
            val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return "UNKNOWN"
            val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("MissingPermission")
                manager.callStateForSubscription
            } else {
                @Suppress("DEPRECATION")
                manager.callState
            }
            when (state) {
                TelephonyManager.CALL_STATE_IDLE -> "IDLE"
                TelephonyManager.CALL_STATE_RINGING -> "RINGING"
                TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
                else -> "UNKNOWN"
            }
        }.getOrDefault("UNKNOWN")
    }

    private fun hasPermission(permission: String): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
