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
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute

@Database(
    entities = [
        ProxyEntity::class,
        RouteEntity::class,
        RouteEntryEntity::class,
        GlobalExclusionEntity::class
    ],
    version = 8,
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
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .build()

        /**
         * v8 adds route isolation: newline-joined ids of routes a route must
         * not claim (live references, not copies). Default '' = off, so a
         * v0.7.14 profile loads with identical routing.
         */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `routes` ADD COLUMN `excludedRouteIds` TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * v7 adds the optional provider app to proxies: the package whose own
         * upstream traffic must never enter the tunnel.
         */
        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `proxies` ADD COLUMN `providerApp` TEXT")
            }
        }

        /**
         * v6 adds the per-route fallback target (proxy id or DIRECT/BLOCK,
         * empty = none). Existing routes keep no fallback.
         */
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `routes` ADD COLUMN `fallbackTarget` TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * v5 adds the full-include flag: a route that claims every flow no
         * other route claimed. Existing routes keep matching exactly as
         * before (flag defaults to 0); the built-in DEFAULT route is created
         * by the routes screen on first launch after the update.
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `routes` ADD COLUMN `fullInclude` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v3 named the two tables `rules` / `rule_entries`; v0.4.1 speaks of
         * routes everywhere, so v4 renames them back. ALTER TABLE ... RENAME
         * keeps every row, column and type untouched.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `rules` RENAME TO `routes`")
                db.execSQL("ALTER TABLE `rule_entries` RENAME TO `route_entries`")
            }
        }

        /**
         * v2 routes belonged to proxies (id == proxy id, one per proxy).
         * v3 turns each route into a standalone rule: [RouteEntity.name] is the
         * proxy's name, [RouteEntity.target] is the proxy it sends to. Entries
         * keep their routeId, which is also the rule id. The old tables are
         * dropped only after the copy.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `rules` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`target` TEXT NOT NULL, `kind` TEXT NOT NULL, `position` INTEGER NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `rules` (`id`, `name`, `target`, `kind`, `position`, `enabled`) " +
                        "SELECT `id`, " +
                        "CASE WHEN `kind` = 'PROXY' THEN COALESCE(" +
                        "(SELECT `name` FROM `proxies` WHERE `proxies`.`id` = `routes`.`id`), `routes`.`id`) " +
                        "ELSE `routes`.`id` END, " +
                        "`id`, `kind`, `position`, `enabled` FROM `routes`"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `rule_entries` (`id` TEXT NOT NULL, " +
                        "`routeId` TEXT NOT NULL, `listType` TEXT NOT NULL, `enabled` INTEGER NOT NULL, " +
                        "`position` INTEGER NOT NULL, `apps` TEXT NOT NULL, `domains` TEXT NOT NULL, " +
                        "`targets` TEXT NOT NULL, `ports` TEXT NOT NULL, `protocols` TEXT NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `rule_entries` (`id`, `routeId`, `listType`, `enabled`, " +
                        "`position`, `apps`, `domains`, `targets`, `ports`, `protocols`) " +
                        "SELECT `id`, `routeId`, `listType`, `enabled`, `position`, `apps`, `domains`, " +
                        "`targets`, `ports`, `protocols` FROM `route_entries`"
                )
                db.execSQL("DROP TABLE IF EXISTS `routes`")
                db.execSQL("DROP TABLE IF EXISTS `route_entries`")
            }
        }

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
                fun write(listType: String, list: List<RouteEntry>) = list.forEachIndexed { index, e ->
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
