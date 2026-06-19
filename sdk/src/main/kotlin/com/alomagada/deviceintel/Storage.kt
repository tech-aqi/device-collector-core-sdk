package com.alomagada.deviceintel

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

internal class SecureStorageService(context: Context) {
    private val preferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "device_intelligence_secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse { throwable ->
        throw DeviceIntelligenceException("EncryptedSharedPreferences initialization failed.", throwable)
    }

    fun readAnonymousId(): String? = preferences.getString(KEY_ANONYMOUS_ID, null)

    fun saveAnonymousId(anonymousId: String) {
        preferences.edit().putString(KEY_ANONYMOUS_ID, anonymousId).apply()
    }

    fun readSession(): SessionModel? {
        val sessionId = preferences.getString(KEY_SESSION_ID, null)
        val sessionSecret = preferences.getString(KEY_SESSION_SECRET, null)
        val expiresAt = preferences.getString(KEY_EXPIRES_AT, null)
        if (sessionId.isNullOrBlank() || sessionSecret.isNullOrBlank() || expiresAt.isNullOrBlank()) {
            return null
        }
        return SessionModel(sessionId, sessionSecret, expiresAt)
    }

    fun saveSession(session: SessionModel) {
        preferences.edit()
            .putString(KEY_SESSION_ID, session.sessionId)
            .putString(KEY_SESSION_SECRET, session.sessionSecret)
            .putString(KEY_EXPIRES_AT, session.expiresAt)
            .apply()
    }

    fun clearSession() {
        preferences.edit()
            .remove(KEY_SESSION_ID)
            .remove(KEY_SESSION_SECRET)
            .remove(KEY_EXPIRES_AT)
            .apply()
    }

    fun clearAll() {
        preferences.edit()
            .remove(KEY_ANONYMOUS_ID)
            .remove(KEY_SESSION_ID)
            .remove(KEY_SESSION_SECRET)
            .remove(KEY_EXPIRES_AT)
            .apply()
    }

    companion object {
        private const val KEY_ANONYMOUS_ID = "di_anonymous_id"
        private const val KEY_SESSION_ID = "di_session_id"
        private const val KEY_SESSION_SECRET = "di_session_secret"
        private const val KEY_EXPIRES_AT = "di_expires_at"
    }
}

@Entity(tableName = "events")
internal data class EventEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "event_type")
    val eventType: String,
    @ColumnInfo(name = "event_time")
    val eventTime: String,
    val payload: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int
)

@Dao
internal interface EventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: EventEntity)

    @Query("SELECT * FROM events ORDER BY created_at ASC LIMIT :limit")
    suspend fun nextBatch(limit: Int): List<EventEntity>

    @Query("SELECT COUNT(*) FROM events")
    suspend fun count(): Int

    @Query("DELETE FROM events WHERE event_id IN (SELECT event_id FROM events ORDER BY created_at ASC LIMIT :limit)")
    suspend fun deleteOldest(limit: Int)

    @Query("DELETE FROM events WHERE event_id IN (:eventIds)")
    suspend fun deleteByIds(eventIds: List<String>)

    @Query("UPDATE events SET attempt_count = attempt_count + 1 WHERE event_id IN (:eventIds)")
    suspend fun incrementAttempts(eventIds: List<String>)

    @Query("DELETE FROM events")
    suspend fun clear()
}

@Database(entities = [EventEntity::class], version = 1, exportSchema = false)
internal abstract class EventQueueDatabase : RoomDatabase() {
    abstract fun eventDao(): EventDao

    companion object {
        fun open(context: Context): EventQueueDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                EventQueueDatabase::class.java,
                "device_intelligence_events.db"
            ).build()
        }
    }
}

internal class EventQueueRepository(private val dao: EventDao) {
    suspend fun enqueue(event: EventModel, maxQueueSize: Int) {
        dao.insert(
            EventEntity(
                eventId = event.eventId,
                eventType = event.eventType,
                eventTime = event.eventTime,
                payload = JsonCodec.encode(event.payload),
                createdAt = System.currentTimeMillis(),
                attemptCount = 0
            )
        )
        val count = dao.count()
        if (count > maxQueueSize) {
            dao.deleteOldest(count - maxQueueSize)
        }
    }

    suspend fun nextBatch(limit: Int): List<QueuedEvent> {
        return dao.nextBatch(limit).map { entity ->
            QueuedEvent(
                event = EventModel(
                    eventId = entity.eventId,
                    eventType = entity.eventType,
                    eventTime = entity.eventTime,
                    payload = JsonMapParser.parseObject(entity.payload)
                ),
                attemptCount = entity.attemptCount
            )
        }
    }

    suspend fun deleteByIds(eventIds: List<String>) {
        if (eventIds.isNotEmpty()) {
            dao.deleteByIds(eventIds)
        }
    }

    suspend fun incrementAttempts(eventIds: List<String>) {
        if (eventIds.isNotEmpty()) {
            dao.incrementAttempts(eventIds)
        }
    }

    suspend fun clear() {
        dao.clear()
    }
}

internal object JsonMapParser {
    fun parseObject(text: String): Map<String, Any?> {
        return fromJsonObject(org.json.JSONObject(text))
    }

    private fun fromJsonObject(json: org.json.JSONObject): Map<String, Any?> {
        val values = linkedMapOf<String, Any?>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            values[key] = fromJsonValue(json.get(key))
        }
        return values
    }

    private fun fromJsonArray(array: org.json.JSONArray): List<Any?> {
        return (0 until array.length()).map { fromJsonValue(array.get(it)) }
    }

    private fun fromJsonValue(value: Any?): Any? {
        return when (value) {
            null, org.json.JSONObject.NULL -> null
            is org.json.JSONObject -> fromJsonObject(value)
            is org.json.JSONArray -> fromJsonArray(value)
            else -> value
        }
    }
}
