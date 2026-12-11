package hamsafar.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import hamsafar.domain.LegacyMigration
import hamsafar.domain.LegacyRule
import hamsafar.domain.FlowInfo
import hamsafar.domain.RuleEntry
import hamsafar.domain.TunnelRoute

@Database(
    entities = [
        ProxyEntity::class,
        RouteEntity::class,
        RouteEntryEntity::class,
        GlobalExclusionEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class HamsafarDatabase : RoomDatabase() {
    abstract fun routeDao(): RouteDao
    abstract fun proxyDao(): ProxyDao
    abstract fun globalExclusionDao(): GlobalExclusionDao

    companion object {
        const val NAME = "hamsafar.db"

        fun build(context: Context): HamsafarDatabase =
            Room.databaseBuilder(context.applicationContext, HamsafarDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2)
                .build()

        /**
         * v1 had one flat rule list with an action (PROXY x / DIRECT / BLOCK).
         * v2 gives each route its own include/exclude lists, so every old rule
         * is replayed through [LegacyMigration] (same pure function the import
         * path and the JVM tests use) and written into the new tables. The old
         * table is dropped only after the copy; nothing is ever deleted before
         * it has been written to its new home.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `routes` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`position` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `route_entries` (`id` TEXT NOT NULL, " +
                        "`routeId` TEXT NOT NULL, `listType` TEXT NOT NULL, `enabled` INTEGER NOT NULL, " +
                        "`position` INTEGER NOT NULL, `apps` TEXT NOT NULL, `domains` TEXT NOT NULL, " +
                        "`targets` TEXT NOT NULL, `ports` TEXT NOT NULL, `protocols` TEXT NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `global_exclusions` (`id` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `position` INTEGER NOT NULL, `apps` TEXT NOT NULL, " +
                        "`domains` TEXT NOT NULL, `targets` TEXT NOT NULL, `ports` TEXT NOT NULL, " +
                        "`protocols` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )

                val legacy = readLegacyRules(db)
                val proxyIds = db.query("SELECT id FROM proxies").use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0)) }
                }
                val result = LegacyMigration.migrate(legacy, proxyIds)

                for ((index, route) in result.routes.withIndex()) {
                    db.execSQL(
                        "INSERT OR REPLACE INTO routes (id, kind, position, enabled) VALUES (?, ?, ?, 1)",
                        arrayOf<Any?>(route.id, route.kind.name, index)
                    )
                    writeEntries(db, route)
                }
                db.execSQL("DROP TABLE IF EXISTS `rules`")
            }

            private fun writeEntries(db: SupportSQLiteDatabase, route: TunnelRoute) {
                fun write(listType: String, list: List<RuleEntry>) = list.forEachIndexed { index, e ->
                    db.execSQL(
                        "INSERT OR REPLACE INTO route_entries (id, routeId, listType, enabled, position, " +
                            "apps, domains, targets, ports, protocols) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        arrayOf<Any?>(
                            e.id, route.id, listType, if (e.enabled) 1 else 0, index,
                            encodeList(e.apps), encodeList(e.domains), encodeList(e.targets),
                            encodeList(e.ports), encodeProtocols(e.protocols)
                        )
                    )
                }
                write(LIST_INCLUDE, route.includes)
                write(LIST_EXCLUDE, route.excludes)
            }

            private fun readLegacyRules(db: SupportSQLiteDatabase): List<LegacyRule> {
                val out = ArrayList<LegacyRule>()
                db.query("SELECT * FROM rules ORDER BY position ASC").use { c ->
                    while (c.moveToNext()) {
                        fun col(name: String) = c.getColumnIndex(name).let { if (it >= 0) c.getString(it) else null }
                        out += LegacyRule(
                            id = col("id").orEmpty(),
                            apps = decodeList(col("apps").orEmpty()),
                            domains = decodeList(col("domains").orEmpty()),
                            ipCidrs = decodeList(col("ipCidrs").orEmpty()),
                            ports = decodeList(col("ports").orEmpty()),
                            protocols = decodeProtocols(col("protocols").orEmpty())
                                .mapNotNull { runCatching { FlowInfo.Protocol.valueOf(it.name) }.getOrNull() }
                                .toSet(),
                            actionType = col("actionType").orEmpty(),
                            actionProxyId = col("actionProxyId"),
                            position = c.getColumnIndex("position").let { i -> if (i >= 0) c.getInt(i) else out.size }
                        )
                    }
                }
                return out
            }
        }
    }
}
