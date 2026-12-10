package hamsafar.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface RuleDao {
    @Query("SELECT * FROM rules ORDER BY position ASC")
    suspend fun all(): List<RuleEntity>

    @Query("SELECT * FROM rules ORDER BY position ASC")
    fun observe(): Flow<List<RuleEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: RuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<RuleEntity>)

    @Query("DELETE FROM rules WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE rules SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM rules")
    suspend fun deleteAll()

    /** Replaces the whole rule list atomically; positions are rewritten by the caller. */
    @Transaction
    suspend fun replaceAll(rules: List<RuleEntity>) {
        deleteAll()
        upsertAll(rules)
    }
}

@Dao
interface ProxyDao {
    @Query("SELECT * FROM proxies ORDER BY name ASC")
    suspend fun all(): List<ProxyEntity>

    @Query("SELECT * FROM proxies ORDER BY name ASC")
    fun observe(): Flow<List<ProxyEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(proxy: ProxyEntity)

    @Query("DELETE FROM proxies WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT COUNT(*) FROM proxies WHERE enabled = 1")
    suspend fun enabledCount(): Int
}
