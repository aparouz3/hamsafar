package hamsafar.app.data

import hamsafar.app.data.db.GlobalExclusionDao
import hamsafar.app.data.db.ProxyDao
import hamsafar.app.data.db.RouteDao
import hamsafar.app.data.db.toDomain
import hamsafar.app.data.db.toEntities
import hamsafar.app.data.db.toEntity
import hamsafar.app.data.db.toGlobalEntity
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** Routes in priority order, each with its include/exclude entries. */
class RouteRepository(private val dao: RouteDao) {

    fun observe(): Flow<List<TunnelRoute>> =
        combine(dao.observeRoutes(), dao.observeEntries()) { routes, entries ->
            routes.sortedBy { it.position }.map { it.toDomain(entries) }
        }.flowOn(Dispatchers.IO)

    suspend fun current(): List<TunnelRoute> {
        val entries = dao.allEntries()
        return dao.allRoutes().sortedBy { it.position }.map { it.toDomain(entries) }
    }

    /** Appends the route at the end of the priority list (or keeps its slot). */
    suspend fun upsert(route: TunnelRoute) {
        val routes = dao.allRoutes()
        val position = routes.firstOrNull { it.id == route.id }?.position ?: routes.size
        val parts = route.toEntities(position)
        @Suppress("UNCHECKED_CAST")
        dao.upsertRoute(parts.first() as hamsafar.app.data.db.RouteEntity)
        dao.deleteEntriesFor(route.id)
        @Suppress("UNCHECKED_CAST")
        dao.upsertEntries(parts.drop(1) as List<hamsafar.app.data.db.RouteEntryEntity>)
    }

    /** Persists a reordered list; array index becomes the priority. */
    suspend fun replaceAll(routes: List<TunnelRoute>) {
        val routeRows = ArrayList<hamsafar.app.data.db.RouteEntity>()
        val entryRows = ArrayList<hamsafar.app.data.db.RouteEntryEntity>()
        routes.forEachIndexed { index, route ->
            val parts = route.toEntities(index)
            routeRows += parts.first() as hamsafar.app.data.db.RouteEntity
            parts.drop(1).forEach { entryRows += it as hamsafar.app.data.db.RouteEntryEntity }
        }
        dao.replaceAll(routeRows, entryRows)
    }

    suspend fun delete(id: String) {
        dao.deleteEntriesFor(id)
        dao.deleteRoute(id)
    }

    /** Removes every route that sends traffic to [target] (deleted proxy). */
    suspend fun deleteTargeting(target: String) {
        dao.deleteEntriesTargeting(target)
        dao.deleteRoutesTargeting(target)
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = dao.setRouteEnabled(id, enabled)
}

/** Global exclusions: matching traffic never enters the tunnel logic. */
class GlobalExclusionRepository(private val dao: GlobalExclusionDao) {

    fun observe(): Flow<List<RouteEntry>> =
        dao.observe().map { list ->
            list.sortedBy { it.position }.map { it.toDomain() }
        }.flowOn(Dispatchers.IO)

    suspend fun current(): List<RouteEntry> =
        dao.all().sortedBy { it.position }.map { it.toDomain() }

    suspend fun replaceAll(entries: List<RouteEntry>) =
        dao.replaceAll(entries.mapIndexed { index, entry -> entry.toGlobalEntity(index) })

    suspend fun delete(id: String) = dao.delete(id)
}

class ProxyRepository(private val dao: ProxyDao) {

    fun observe(): Flow<List<ProxyProfile>> =
        dao.observe().map { list -> list.map { it.toDomain() } }.flowOn(Dispatchers.IO)

    suspend fun current(): List<ProxyProfile> = dao.all().map { it.toDomain() }

    suspend fun upsert(proxy: ProxyProfile) = dao.upsert(proxy.toEntity())

    suspend fun delete(id: String) = dao.delete(id)

    suspend fun hasEnabledProxy(): Boolean = dao.enabledCount() > 0
}
