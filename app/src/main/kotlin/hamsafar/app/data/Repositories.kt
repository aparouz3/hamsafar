package hamsafar.app.data

import hamsafar.app.data.db.ProxyDao
import hamsafar.app.data.db.RuleDao
import hamsafar.app.data.db.toDomain
import hamsafar.app.data.db.toEntity
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Rules as the data plane sees them: ordered, entity-free. */
class RuleRepository(private val dao: RuleDao) {

    fun observe(): Flow<List<RoutingRule>> = dao.observe().map { list -> list.map { it.toDomain() } }

    suspend fun current(): List<RoutingRule> = dao.all().map { it.toDomain() }

    suspend fun upsert(rule: RoutingRule) {
        // append at the end unless the id already exists
        val existing = dao.all()
        val position = existing.firstOrNull { it.id == rule.id }?.position ?: existing.size
        dao.upsert(rule.toEntity(position))
    }

    suspend fun delete(id: String) = dao.delete(id)

    suspend fun setEnabled(id: String, enabled: Boolean) = dao.setEnabled(id, enabled)

    /** Persists an ordered list; array index becomes the position. */
    suspend fun replaceAll(rules: List<RoutingRule>) =
        dao.replaceAll(rules.mapIndexed { index, rule -> rule.toEntity(index) })
}

class ProxyRepository(private val dao: ProxyDao) {

    fun observe(): Flow<List<ProxyProfile>> = dao.observe().map { list -> list.map { it.toDomain() } }

    suspend fun current(): List<ProxyProfile> = dao.all().map { it.toDomain() }

    suspend fun upsert(proxy: ProxyProfile) = dao.upsert(proxy.toEntity())

    suspend fun delete(id: String) = dao.delete(id)

    suspend fun hasEnabledProxy(): Boolean = dao.enabledCount() > 0
}

/** Proxy ids referenced by PROXY rules; used to block deleting a proxy in use. */
fun List<RoutingRule>.referencedProxyIds(): Set<String> =
    mapNotNull { (it.action as? RouteDecision.Proxy)?.profileId }.toSet()
