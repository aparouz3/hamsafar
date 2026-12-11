package hamsafar.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface RouteDao {
    @Query("SELECT * FROM routes ORDER BY position ASC")
    suspend fun allRoutes(): List<RouteEntity>

    @Query("SELECT * FROM routes ORDER BY position ASC")
    fun observeRoutes(): Flow<List<RouteEntity>>

    @Query("SELECT * FROM route_entries")
    suspend fun allEntries(): List<RouteEntryEntity>

    @Query("SELECT * FROM route_entries")
    fun observeEntries(): Flow<List<RouteEntryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoute(route: RouteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRouteEntry(entry: RouteEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoutes(routes: List<RouteEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntries(entries: List<RouteEntryEntity>)

    @Query("DELETE FROM routes")
    suspend fun deleteAllRoutes()

    @Query("DELETE FROM route_entries")
    suspend fun deleteAllEntries()

    @Query("DELETE FROM route_entries WHERE routeId = :routeId")
    suspend fun deleteEntriesFor(routeId: String)

    @Query("DELETE FROM routes WHERE id = :id")
    suspend fun deleteRoute(id: String)

    @Query("UPDATE routes SET enabled = :enabled WHERE id = :id")
    suspend fun setRouteEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM route_entries WHERE routeId IN (SELECT id FROM routes WHERE target = :target)")
    suspend fun deleteEntriesTargeting(target: String)

    @Query("DELETE FROM routes WHERE target = :target")
    suspend fun deleteRoutesTargeting(target: String)

    /** Rewrites the whole routing table atomically; positions come from list order. */
    @Transaction
    suspend fun replaceAll(routes: List<RouteEntity>, entries: List<RouteEntryEntity>) {
        deleteAllEntries()
        deleteAllRoutes()
        upsertRoutes(routes)
        upsertEntries(entries)
    }
}

@Dao
interface GlobalExclusionDao {
    @Query("SELECT * FROM global_exclusions ORDER BY position ASC")
    suspend fun all(): List<GlobalExclusionEntity>

    @Query("SELECT * FROM global_exclusions ORDER BY position ASC")
    fun observe(): Flow<List<GlobalExclusionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<GlobalExclusionEntity>)

    @Query("DELETE FROM global_exclusions WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM global_exclusions")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(entries: List<GlobalExclusionEntity>) {
        deleteAll()
        upsertAll(entries)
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
