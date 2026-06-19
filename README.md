# Device Intelligence Android Core SDK

Android core SDK berbentuk `.aar` untuk mengumpulkan device intelligence signal, membuat backend session, menyimpan event secara lokal, dan mengirim signed event batch. Repo ini sengaja dibuat Android-only agar Flutter nanti cukup menjadi wrapper tipis di atas `.aar`.

## Apa Yang Dibangun

SDK ini memindahkan logic non-Flutter ke Android native:

- Session bootstrap ke backend lewat `POST /session/init`.
- `anonymous_id`, `session_id`, `session_secret`, dan `expires_at` disimpan di `EncryptedSharedPreferences`.
- Event tracking masuk ke local Room database dulu, bukan langsung dikirim.
- Flush mengirim batch ke `POST /events/batch` dengan HMAC-SHA256 signature.
- Retry memakai exponential backoff.
- Device snapshot/context diambil langsung dari Android APIs.
- Lifecycle observer menghitung app usage time dan memicu flush saat app start/stop.
- Public API dibuat Java-friendly, tetap nyaman juga dipakai dari Kotlin dan Flutter Android wrapper.

Output utama:

```text
sdk/build/outputs/aar/sdk-release.aar
```

Maven local artifact:

```text
~/.m2/repository/com/alomagada/device-intelligence-sdk/1.0.0/device-intelligence-sdk-1.0.0.aar
```

## Struktur Repo

```text
device-collector-core-sdk/
  build.gradle
  settings.gradle
  gradlew
  sdk/
    build.gradle
    consumer-rules.pro
    src/main/AndroidManifest.xml
    src/main/kotlin/com/alomagada/deviceintel/
    src/main/java/com/alomagada/deviceintel/
    src/test/kotlin/com/alomagada/deviceintel/
    src/test/java/com/alomagada/deviceintel/
```

File penting:

- `DeviceIntelligenceSdk.kt`: facade utama callback-based.
- `DeviceIntelligenceJava.java`: facade eksplisit untuk consumer Java.
- `DeviceIntelligenceSdkKtx.kt`: extension suspend untuk Kotlin.
- `PublicApi.kt`: config, callback, result, error, dan public model.
- `CoreServices.kt`: session, event flow, signing, HTTP, fingerprint, retry.
- `Storage.kt`: `EncryptedSharedPreferences` dan Room event queue.
- `AndroidDeviceDetector.kt`: Android device snapshot/context/root detection.

## Java, Kotlin, Dan Flutter

Tidak wajib punya file `.java` agar `.aar` bisa dipakai Java. Kotlin compile ke JVM bytecode, jadi class Kotlin tetap callable dari Java.

Tetapi API publik harus Java-friendly. Karena itu SDK ini memakai:

- Class biasa, bukan sealed-only public contract.
- Builder untuk config.
- Callback interface, bukan public API yang wajib `suspend`.
- Getter/model sederhana.
- `Map<String, Object>` atau JSON-safe payload.

`DeviceIntelligenceJava.java` disediakan sebagai facade tambahan agar consumer Java dan IDE lebih jelas melihat entrypoint Java. Internal SDK tetap lebih banyak Kotlin karena Android async/storage/network lebih ringkas dikelola di Kotlin.

Flutter nanti tidak perlu membawa logic collector lagi. Flutter Android plugin cukup memanggil `.aar` ini dari sisi Android, lalu expose method ke Dart lewat `MethodChannel`.

## Build

Pastikan `local.properties` menunjuk ke Android SDK:

```properties
sdk.dir=/home/Azzarnuji/Android/Sdk
```

Build `.aar`:

```bash
./gradlew :sdk:assembleRelease
```

Publish ke Maven local:

```bash
./gradlew :sdk:publishToMavenLocal
```

Run unit test:

```bash
./gradlew :sdk:testReleaseUnitTest
```

Acceptance check yang saat ini sudah sukses:

```bash
./gradlew :sdk:assembleRelease
./gradlew :sdk:testReleaseUnitTest
./gradlew :sdk:publishToMavenLocal
```

Catatan environment: di beberapa sandbox/terminal terbatas, Gradle bisa gagal load native services. Jalankan dari terminal normal kalau itu terjadi.

## Install Ke Android App

### Opsi 1: Maven Local

Tambahkan `mavenLocal()` di app consumer:

```gradle
repositories {
    google()
    mavenCentral()
    mavenLocal()
}
```

Tambahkan dependency:

```gradle
dependencies {
    implementation 'com.alomagada:device-intelligence-sdk:1.0.0'
}
```

### Opsi 2: Direct AAR

Copy/use artifact:

```text
sdk/build/outputs/aar/sdk-release.aar
```

Lalu di app consumer:

```gradle
dependencies {
    implementation files('libs/sdk-release.aar')
}
```

Kalau memakai direct `.aar`, pastikan transitive dependencies seperti Room, AndroidX Security Crypto, Lifecycle, dan Coroutines ikut tersedia di host app. Maven local/private Maven lebih disarankan karena dependency metadata ikut terbawa.

## Kotlin Usage

Callback API:

```kotlin
val sdk = DeviceIntelligenceSdk()
val config = DeviceIntelligenceConfig.Builder("app_xxx")
    .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
    .setEnableDebugLog(true)
    .build()

sdk.initialize(applicationContext, config, object : SdkCallback<SdkResult> {
    override fun onSuccess(result: SdkResult) {
        sdk.track(
            "checkout.tap",
            mapOf("screen" to "checkout", "button" to "pay"),
            object : SdkCallback<SdkResult> {
                override fun onSuccess(result: SdkResult) = Unit
                override fun onError(error: SdkError) = Unit
            }
        )
    }

    override fun onError(error: SdkError) {
        // Inspect error.code and error.message.
    }
})
```

Kotlin coroutine convenience:

```kotlin
val sdk = DeviceIntelligenceSdk()
val config = DeviceIntelligenceConfig.Builder("app_xxx")
    .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
    .build()

sdk.initializeAwait(applicationContext, config)
sdk.setUserId("user_123")
sdk.trackAwait("checkout.tap", mapOf("screen" to "checkout"))
sdk.flushAwait()

val snapshot = sdk.detectAwait().getValues()
val rooted = sdk.isRootedAwait().value
```

## Java Usage

Java-first facade:

```java
DeviceIntelligenceJava sdk = new DeviceIntelligenceJava();

DeviceIntelligenceConfig config = DeviceIntelligenceJava.configBuilder("app_xxx")
        .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
        .setEnableDebugLog(true)
        .build();

sdk.initialize(getApplicationContext(), config, new SdkCallback<SdkResult>() {
    @Override
    public void onSuccess(SdkResult result) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("screen", "checkout");
        payload.put("button", "pay");

        sdk.track("checkout.tap", payload, new SdkCallback<SdkResult>() {
            @Override
            public void onSuccess(SdkResult result) {
            }

            @Override
            public void onError(SdkError error) {
            }
        });
    }

    @Override
    public void onError(SdkError error) {
    }
});
```

Java juga bisa langsung pakai `DeviceIntelligenceSdk`, tetapi `DeviceIntelligenceJava` sengaja disediakan supaya entrypoint Java terlihat eksplisit.

## Flutter Wrapper Usage

Flutter package nantinya cukup membuat Android plugin tipis:

```kotlin
class DeviceIntelligenceFlutterPlugin : MethodCallHandler {
    private val sdk = DeviceIntelligenceSdk()

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "initialize" -> {
                val config = DeviceIntelligenceConfig.Builder(call.argument<String>("appKey")!!)
                    .setEnvironment(DeviceIntelligenceEnvironment.SANDBOX)
                    .build()

                sdk.initialize(context, config, result.asSdkCallback())
            }

            "track" -> {
                val eventType = call.argument<String>("eventType")!!
                val payload = call.argument<Map<String, Any?>>("payload") ?: emptyMap()
                sdk.track(eventType, payload, result.asSdkCallback())
            }
        }
    }
}
```

Flutter side tidak perlu lagi menyimpan session, membuat fingerprint, queue SQLite, signing, atau HTTP batch. Semua itu sudah di `.aar`.

## Public API

Main facade:

```text
DeviceIntelligenceSdk
DeviceIntelligenceJava
```

Methods:

```text
initialize(Context, DeviceIntelligenceConfig, SdkCallback<SdkResult>)
setUserId(String)
track(String, Map<String, Any?>, SdkCallback<SdkResult>)
flush(SdkCallback<SdkResult>)
detect(SdkCallback<DeviceSnapshotResult>)
getContext(SdkCallback<DeviceContextResult>)
isRooted(SdkCallback<BooleanResult>)
clear(boolean disposeOnly, SdkCallback<SdkResult>)
```

Kotlin extension:

```text
initializeAwait(...)
trackAwait(...)
flushAwait()
detectAwait()
isRootedAwait()
clearAwait(...)
```

Config:

```text
DeviceIntelligenceConfig.Builder(appKey)
  setEnvironment(PRODUCTION | SANDBOX | LOCAL)
  setEndpointOverride(String?)
  setBatchSize(Int)
  setFlushIntervalMs(Long)
  setMaxRetry(Int)
  setMaxQueueSize(Int)
  setEnableAutoFlush(Boolean)
  setEnableDebugLog(Boolean)
  setAutoRequestPermissions(Boolean)
```

Default values:

```text
environment = PRODUCTION
batchSize = 20
flushIntervalMs = 30000
maxRetry = 3
maxQueueSize = 1000
enableAutoFlush = true
enableDebugLog = false
autoRequestPermissions = false
```

Endpoint mapping:

```text
PRODUCTION -> https://api.deviceintelligence.com
SANDBOX    -> https://dev-api.deviceintelligence.com
LOCAL      -> http://localhost:8080
```

`endpointOverride` menang atas environment.

## Data Flow

### Initialize

1. Validate config.
2. Initialize encrypted storage.
3. Open Room event database.
4. Build Android detector.
5. Read or create `anonymous_id`.
6. Collect device snapshot.
7. Hash device fingerprint.
8. Reuse saved session if still valid.
9. Otherwise call `POST /session/init`.
10. Save session into `EncryptedSharedPreferences`.
11. Start lifecycle observer and optional auto flush.

### Track

1. Validate `eventType`.
2. Validate payload is JSON-safe.
3. Ensure session exists.
4. Add `user_id` if `setUserId()` was called.
5. Create event UUID and UTC event time.
6. Insert event into Room queue.
7. Trim oldest events if queue exceeds `maxQueueSize`.

### Flush

1. Read FIFO batch from Room.
2. Ensure session is valid.
3. Collect fresh device context.
4. Build event batch body.
5. Create nonce and timestamp.
6. Sign canonical request using HMAC-SHA256 and `session_secret`.
7. Send `POST /events/batch`.
8. Delete sent events on success.
9. Retry with exponential backoff on failure.
10. Increment `attempt_count` after final failure.

## Backend Contract

Session init:

```text
POST /session/init
```

Headers:

```text
Content-Type: application/json
X-App-Key: <app_key>
X-SDK-Version: 1.0.0
```

Body:

```json
{
  "app_key": "app_xxx",
  "anonymous_id": "uuid",
  "platform": "android",
  "application": {
    "package_name": "com.example.app",
    "version": "1.0.0",
    "build_number": "1"
  },
  "device_fingerprint_hash": "sha256_hex",
  "device_snapshot": {}
}
```

Response can be either wrapped in `data` or flat:

```json
{
  "data": {
    "session_id": "sess_123",
    "session_secret": "secret",
    "expires_at": "2026-06-04T10:00:00Z"
  }
}
```

Event batch:

```text
POST /events/batch
```

Headers:

```text
Content-Type: application/json
X-App-Key: <app_key>
X-Session-Timestamp: <unix_seconds>
X-Session-Nonce: <uuid>
X-Session-Payload-Hash: <sha256_hex_body>
X-Session-Signature: <base64_hmac>
X-SDK-Version: 1.0.0
```

Canonical string:

```text
METHOD
PATH
APP_KEY
SESSION_ID
TIMESTAMP
NONCE
PAYLOAD_HASH
```

Signature:

```text
base64(HMAC_SHA256(session_secret, canonical_string))
```

## Storage

Encrypted storage:

```text
EncryptedSharedPreferences name: device_intelligence_secure
```

Keys:

```text
di_anonymous_id
di_session_id
di_session_secret
di_expires_at
```

Policy:

- No plaintext fallback.
- If encrypted storage init/read/write fails, SDK returns `SdkError` from `initialize` or the active operation.
- `clear(false)` removes encrypted session data and queued events.
- `clear(true)` disposes runtime behavior but keeps persisted session and anonymous id.

Event queue database:

```text
device_intelligence_events.db
```

Room table:

```text
events(
  event_id TEXT PRIMARY KEY,
  event_type TEXT,
  event_time TEXT,
  payload TEXT,
  created_at INTEGER,
  attempt_count INTEGER
)
```

## Device Signals

Snapshot includes:

- Application package and signing certificate hash.
- Android ID.
- Brand, manufacturer, model, device name.
- OS version and SDK int.
- Relevant non-sensitive system properties.
- Root/emulator status.
- Network type, local IP, VPN, proxy.
- Location mock/fake GPS status when permission allows.
- SIM state, operator name, active SIM slots when permission allows.
- Call state when permission allows.
- Device uptime.

Context includes runtime subset:

- Timing plus `app_usage_ms`.
- Network.
- Location.
- Security.
- SIM.
- Call.
- Locale/timezone.

## Permissions

Manifest declares:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.READ_PHONE_STATE" />
```

Behavior:

- Without location permission, fake GPS status degrades to `permission_denied`.
- Without phone permission, SIM/call details degrade to empty or `UNKNOWN`.
- `autoRequestPermissions` only prompts if `initialize` receives an `Activity` context.
- If `initialize` receives application context, SDK does not prompt permissions and continues with best-effort detection.

## Payload Rules

`track()` accepts JSON-safe payload only:

```text
String
Number
Boolean
Map<String, Object>
List<Object>
null
```

Unsupported objects throw an error through callback.

Example:

```kotlin
sdk.track(
    "checkout.pay_tap",
    mapOf(
        "screen" to "checkout",
        "amount" to 120000,
        "success" to true
    ),
    callback
)
```

## Error Handling

Callbacks return:

```text
onSuccess(result)
onError(error)
```

`SdkError` fields:

```text
code
message
causeClassName
```

Common codes:

```text
initialize
track
flush
detect
context
is_rooted
clear
```

The code identifies which SDK operation failed. The message contains the underlying failure.

## VSCode Notes

Recommended extensions are listed in:

```text
.vscode/extensions.json
```

Settings are in:

```text
.vscode/settings.json
```

If files look red in VSCode:

1. Open the repo root: `device-collector-core-sdk`, not only `sdk/src`.
2. Install Java Extension Pack and Kotlin extension.
3. Reload VSCode window.
4. Let VSCode import Gradle using `./gradlew`.
5. Run `./gradlew :sdk:assembleRelease` once from terminal.

If Gradle says Android SDK is missing, create:

```properties
sdk.dir=/home/Azzarnuji/Android/Sdk
```

inside `local.properties`.

## Testing

Current tests cover:

- Endpoint resolution.
- Fingerprint hash ignores local IP.
- HMAC signing.
- Retry backoff.
- Session expiry.
- Java API compatibility.

Run:

```bash
./gradlew :sdk:testReleaseUnitTest
```

## Current Limitations

- No certificate pinning yet.
- Event `attempt_count` is incremented but not yet used for dead-letter/drop policy.
- User activity observer from Flutter is not ported here because this core `.aar` has no UI tree access.
- Permission request is intentionally minimal; production apps may prefer requesting permissions explicitly in app UX.
- Root/emulator/fake GPS detection is best-effort, not a guarantee.

## Recommended Next Step

The next clean layer is a Flutter Android wrapper that maps Dart calls to:

```text
initialize
setUserId
track
flush
detect
getContext
isRooted
clear
```

That wrapper should contain only method-channel translation, argument validation, and result/error mapping. The SDK core logic should stay in this `.aar`.
