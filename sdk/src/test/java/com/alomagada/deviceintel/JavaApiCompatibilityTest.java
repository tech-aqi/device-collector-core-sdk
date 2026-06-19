package com.alomagada.deviceintel;

import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.Map;

public class JavaApiCompatibilityTest {
    @Test
    public void publicApiIsCallableFromJava() {
        DeviceIntelligenceJava sdk = new DeviceIntelligenceJava();
        DeviceIntelligenceConfig config = DeviceIntelligenceJava.configBuilder("app")
                .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
                .setEndpointOverride("https://example.test")
                .setBatchSize(10)
                .setMaxRetry(2)
                .setMaxQueueSize(100)
                .setEnableDebugLog(true)
                .build();
        Map<String, Object> payload = Collections.<String, Object>singletonMap("screen", "checkout");
        SdkCallback<SdkResult> callback = new SdkCallback<SdkResult>() {
            @Override
            public void onSuccess(SdkResult result) {
            }

            @Override
            public void onError(SdkError error) {
            }
        };

        Assert.assertNotNull(sdk);
        Assert.assertEquals("https://example.test/events/batch", config.resolve("/events/batch"));
        Assert.assertEquals("checkout", payload.get("screen"));
        Assert.assertNotNull(callback);
    }
}
