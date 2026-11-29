package com.alto.ai.memory

import android.content.Context
import androidx.room.*

@Entity(
    tableName = "app_actions",
    indices = [Index(value = ["appPackage", "userIntent"], unique = true)]
)
data class CachedActionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val appPackage: String,
    val userIntent: String,
    val actionSequenceJson: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Dao
interface AppActionDao {
    @Query("SELECT * FROM app_actions WHERE appPackage = :pkg AND userIntent = :intent LIMIT 1")
    suspend fun findCachedAction(pkg: String, intent: String): CachedActionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAction(entity: CachedActionEntity)
}

@Database(entities = [CachedActionEntity::class], version = 1, exportSchema = false)
abstract class AppActionDatabase : RoomDatabase() {
    abstract fun actionDao(): AppActionDao

    companion object {
        @Volatile
        private var INSTANCE: AppActionDatabase? = null

        fun getInstance(context: Context): AppActionDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    AppActionDatabase::class.java,
                    "alto_action_memory.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

class LocalMemoryManager(context: Context) {
    private val dao = AppActionDatabase.getInstance(context).actionDao()

    suspend fun getCachedSequence(appPackage: String, intent: String): String? {
        return dao.findCachedAction(appPackage, intent.lowercase().trim())?.actionSequenceJson
    }

    suspend fun saveSuccessfulSequence(appPackage: String, intent: String, jsonSequence: String) {
        dao.upsertAction(
            CachedActionEntity(
                appPackage = appPackage,
                userIntent = intent.lowercase().trim(),
                actionSequenceJson = jsonSequence
            )
        )
    }
}
