package com.alomagada.deviceintel;

import android.content.Context;

import java.util.Map;

/**
 * Java-first facade for applications that prefer a .java entrypoint.
 *
 * The main SDK implementation lives in Kotlin, but this class keeps Java usage
 * explicit and avoids exposing Kotlin-only conveniences to Java consumers.
 */
public final class DeviceIntelligenceJava {
    private final DeviceIntelligenceSdk sdk;

    public DeviceIntelligenceJava() {
        this(new DeviceIntelligenceSdk());
    }

    public DeviceIntelligenceJava(DeviceIntelligenceSdk sdk) {
        this.sdk = sdk;
    }

    public static DeviceIntelligenceConfig.Builder configBuilder(String appKey) {
        return new DeviceIntelligenceConfig.Builder(appKey);
    }

    public DeviceIntelligenceSdk getDelegate() {
        return sdk;
    }

    public void initialize(
            Context context,
            DeviceIntelligenceConfig config,
            SdkCallback<SdkResult> callback
    ) {
        sdk.initialize(context, config, callback);
    }

    /**
     * Sets the user identifier (UUID, email, or phone number) attached to
     * every subsequent {@link #track} call.
     *
     * @param identifier a valid UUID, email address, or phone number string.
     */
    public void setUserIdentifier(String identifier) {
        sdk.setUserIdentifier(identifier);
    }

    /** @deprecated Use {@link #setUserIdentifier(String)} instead. */
    @Deprecated
    public void setUserId(String userId) {
        sdk.setUserIdentifier(userId);
    }

    public void track(
            String eventType,
            Map<String, Object> payload,
            SdkCallback<SdkResult> callback
    ) {
        sdk.track(eventType, payload, callback);
    }

    public void flush(SdkCallback<SdkResult> callback) {
        sdk.flush(callback);
    }

    public void detect(SdkCallback<DeviceSnapshotResult> callback) {
        sdk.detect(callback);
    }

    public void getContext(SdkCallback<DeviceContextResult> callback) {
        sdk.getContext(callback);
    }

    public void isRooted(SdkCallback<BooleanResult> callback) {
        sdk.isRooted(callback);
    }

    public void clear(boolean disposeOnly, SdkCallback<SdkResult> callback) {
        sdk.clear(disposeOnly, callback);
    }
}
