package app.auravpn

import android.app.Application
import app.auravpn.vpn.VpnManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class AuraApp : Application() {
    @Inject lateinit var manager: VpnManager
    @Inject lateinit var scope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        // A session left over from a killed process is released on the server and its secrets are wiped.
        scope.launch { runCatching { manager.recoverStaleSession() } }
    }
}
