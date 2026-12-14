package com.yahea.bot.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "api_keys",
    indices = [Index(value = ["apiKey"], unique = true)]
)
data class ApiKeyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val apiKey: String,
    val label: String,
    val status: String = KeyStatus.ACTIVE.name,
    val cooldownUntilMs: Long = 0L,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val lastUsedAtMs: Long = 0L,
    val lastError: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "gemini_models")
data class GeminiModelEntity(
    @PrimaryKey val modelId: String,
    val displayName: String,
    val description: String,
    val inputTokenLimit: Int,
    val outputTokenLimit: Int,
    val supportsThinking: Boolean,
    val defaultTemperature: Float?,
    val maxTemperature: Float?,
    val defaultTopP: Float?,
    val defaultTopK: Int?,
    val supportedMethodsJson: String,
    val fetchedAtMs: Long
)

@Entity(tableName = "bots")
data class BotEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val systemPrompt: String,
    val modelId: String,
    val thinkingSupportType: String = ThinkingSupportType.LEVEL.name,
    val thinkingLevel: String = ThinkingLevelOption.MEDIUM.apiValue,
    val thinkingBudget: Int = -1,
    val includeThoughts: Boolean = true,
    val temperature: Float? = null,
    val contextTokenLimit: Int = 1_000_000,
    val webSearchEnabled: Boolean = true,
    val phoneControlEnabled: Boolean = true,
    val codingToolsEnabled: Boolean = true,
    val liveVisionEnabled: Boolean = false,
    val voiceRepliesEnabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = BotEntity::class,
            parentColumns = ["id"],
            childColumns = ["botId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["botId", "timestampMs"])]
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val botId: String,
    val role: String,
    val text: String,
    val thoughtsText: String? = null,
    val attachmentsJson: String = "[]",
    val groundingSourcesJson: String = "[]",
    val toolLogsJson: String = "[]",
    val rawModelPartsJson: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

@Dao
interface ApiKeyDao {
    @Query("SELECT * FROM api_keys ORDER BY id ASC")
    fun observeAll(): Flow<List<ApiKeyEntity>>

    @Query("SELECT * FROM api_keys ORDER BY id ASC")
    suspend fun getAllOnce(): List<ApiKeyEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(keys: List<ApiKeyEntity>): List<Long>

    @Query("UPDATE api_keys SET status = :status, cooldownUntilMs = :cooldownUntilMs, lastError = :lastError WHERE id = :id")
    suspend fun updateHealth(id: Long, status: String, cooldownUntilMs: Long, lastError: String?)

    @Query("UPDATE api_keys SET status = 'ACTIVE', cooldownUntilMs = 0, successCount = successCount + 1, lastUsedAtMs = :usedAt, lastError = NULL WHERE id = :id")
    suspend fun markSuccess(id: Long, usedAt: Long)

    @Query("UPDATE api_keys SET failCount = failCount + 1, lastUsedAtMs = :usedAt WHERE id = :id")
    suspend fun incrementFailure(id: Long, usedAt: Long)

    @Query("UPDATE api_keys SET status = 'ACTIVE', cooldownUntilMs = 0, lastError = NULL WHERE status != 'INVALID'")
    suspend fun resetNonInvalidStatuses()

    @Query("DELETE FROM api_keys WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM api_keys WHERE status = 'INVALID'")
    suspend fun deleteInvalidKeys()

    @Query("DELETE FROM api_keys")
    suspend fun deleteAll()
}

@Dao
interface GeminiModelDao {
    @Query("SELECT * FROM gemini_models ORDER BY displayName ASC")
    fun observeAll(): Flow<List<GeminiModelEntity>>

    @Query("SELECT * FROM gemini_models ORDER BY displayName ASC")
    suspend fun getAllOnce(): List<GeminiModelEntity>

    @Query("SELECT * FROM gemini_models WHERE modelId = :modelId LIMIT 1")
    suspend fun getById(modelId: String): GeminiModelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(models: List<GeminiModelEntity>)

    @Query("DELETE FROM gemini_models")
    suspend fun clearAll()
}

@Dao
interface BotDao {
    @Query("SELECT * FROM bots ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<BotEntity>>

    @Query("SELECT * FROM bots WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): BotEntity?

    @Query("SELECT COUNT(*) FROM bots")
    suspend fun getBotCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bot: BotEntity)

    @Query("DELETE FROM bots WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ChatMessageDao {
    @Query("SELECT * FROM chat_messages WHERE botId = :botId ORDER BY timestampMs ASC")
    fun observeForBot(botId: String): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE botId = :botId ORDER BY timestampMs ASC")
    suspend fun getForBotOnce(botId: String): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: ChatMessageEntity)

    @Query("DELETE FROM chat_messages WHERE id = :messageId")
    suspend fun deleteById(messageId: String)

    @Query("DELETE FROM chat_messages WHERE botId = :botId")
    suspend fun clearBotHistory(botId: String)
}

@Database(
    entities = [
        ApiKeyEntity::class,
        GeminiModelEntity::class,
        BotEntity::class,
        ChatMessageEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class BotDatabase : RoomDatabase() {
    abstract fun apiKeyDao(): ApiKeyDao
    abstract fun geminiModelDao(): GeminiModelDao
    abstract fun botDao(): BotDao
    abstract fun chatMessageDao(): ChatMessageDao

    companion object {
        @Volatile
        private var INSTANCE: BotDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE bots ADD COLUMN contextTokenLimit INTEGER NOT NULL DEFAULT 1000000")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE bots ADD COLUMN codingToolsEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        fun getInstance(context: Context): BotDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    BotDatabase::class.java,
                    "monolith_bot.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration(true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
