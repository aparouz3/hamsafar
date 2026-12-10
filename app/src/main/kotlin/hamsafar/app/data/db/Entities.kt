package hamsafar.app.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * List-type fields are stored as newline-joined strings: package names,
 * domains, CIDRs and port specs never contain newlines, so no escaping is
 * needed and the data stays greppable in `adb shell` dumps.
 */
@Entity(tableName = "rules")
data class RuleEntity(
    @PrimaryKey val id: String,
    val enabled: Boolean,
    val apps: String,
    val domains: String,
    val ipCidrs: String,
    val ports: String,
    val protocols: String,
    val actionType: String,
    val actionProxyId: String?,
    val position: Int
)

@Entity(tableName = "proxies")
data class ProxyEntity(
    @PrimaryKey val id: String,
    val name: String,
    val type: String,
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
    val enabled: Boolean
)
