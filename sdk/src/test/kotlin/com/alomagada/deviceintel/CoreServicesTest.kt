package com.alomagada.deviceintel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class CoreServicesTest {
    @Test
    fun configResolvesDefaultEndpoints() {
        assertEquals(
            "https://api.deviceintelligence.com/session/init",
            DeviceIntelligenceConfig.Builder("app").build().resolve("/session/init")
        )
        assertEquals(
            "https://dev-api.deviceintelligence.com/events/batch",
            DeviceIntelligenceConfig.Builder("app")
                .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
                .build()
                .resolve("events/batch")
        )
        assertEquals(
            "http://localhost:8080/session/init",
            DeviceIntelligenceConfig.Builder("app")
                .setEnvironment(DeviceIntelligenceEnvironment.LOCAL)
                .build()
                .resolve("/session/init")
        )
    }

    @Test
    fun fingerprintIgnoresLocalIp() {
        val first = mapOf(
            "network" to mapOf("type" to "wifi", "local_ip" to "192.168.1.1"),
            "hardware" to mapOf("model" to "Pixel")
        )
        val second = mapOf(
            "network" to mapOf("type" to "wifi", "local_ip" to "10.0.0.2"),
            "hardware" to mapOf("model" to "Pixel")
        )
        assertEquals(DeviceFingerprintService.hash(first), DeviceFingerprintService.hash(second))
    }

    @Test
    fun signerBuildsExpectedSignature() {
        val signed = SignerService.sign(
            method = "post",
            path = "/events/batch",
            appKey = "app",
            sessionId = "sess",
            sessionSecret = "secret",
            timestamp = "123",
            nonce = "nonce",
            body = "{\"ok\":true}"
        )
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("secret".toByteArray(), "HmacSHA256"))
        val expected = Base64.getEncoder().encodeToString(mac.doFinal(signed.canonicalString.toByteArray()))
        assertEquals(expected, signed.signature)
    }

    @Test
    fun retryPolicyBacksOffExponentially() {
        val retry = RetryPolicy(maxRetry = 3)
        assertEquals(500L, retry.delayForAttempt(0))
        assertEquals(1000L, retry.delayForAttempt(1))
        assertEquals(2000L, retry.delayForAttempt(2))
    }

    @Test
    fun sessionExpiryUsesUtcInstant() {
        assertTrue(SessionModel("id", "secret", Instant.now().minusSeconds(1).toString()).isExpired())
        assertFalse(SessionModel("id", "secret", Instant.now().plusSeconds(60).toString()).isExpired())
    }

    @Test
    fun debugLogServiceSplitsLongMessagesWithoutLosingContent() {
        val message = "POST http://localhost:8080 " + "a".repeat(25)

        val chunks = DebugLogService.chunkMessage(message, maxChunkSize = 10)

        assertEquals(6, chunks.size)
        assertTrue(chunks.all { it.length <= 10 })
        assertEquals(message, chunks.joinToString(separator = ""))
    }
}
