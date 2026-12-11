package hamsafar.app

import android.content.Context
import hamsafar.app.data.GlobalExclusionRepository
import hamsafar.app.data.ProxyRepository
import hamsafar.app.data.RouteRepository
import hamsafar.app.data.SettingsRepository
import hamsafar.app.data.db.HamsafarDatabase

/**
 * Manual DI container, one per process. Holds the database, repositories
 * and settings. The VPN service and the UI share this single instance.
 */
class AppContainer(context: Context) {

    val database: HamsafarDatabase = HamsafarDatabase.build(context)

    val routes: RouteRepository = RouteRepository(database.routeDao())

    val globalExclusions: GlobalExclusionRepository = GlobalExclusionRepository(database.globalExclusionDao())

    val proxies: ProxyRepository = ProxyRepository(database.proxyDao())

    val settings: SettingsRepository = SettingsRepository(context.applicationContext)
}
