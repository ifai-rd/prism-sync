package app.prismsync

import android.app.Application
import app.prismsync.core.AppState

class PrismApp : Application() {
    lateinit var state: AppState
        private set

    override fun onCreate() {
        super.onCreate()
        state = AppState(this)
    }
}
