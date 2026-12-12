package hamsafar.app

import android.app.Application
import hamsafar.app.ui.UiWatchdog

class HamsafarApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // v0.7.15: main-thread watchdog for ui-stall / screen-open lines.
        UiWatchdog.start()
    }
}
