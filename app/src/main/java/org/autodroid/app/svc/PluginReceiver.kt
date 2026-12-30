package org.autodroid.app.svc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.autodroid.app.engine.PluginRequests

/** Un plugin chiede di essere interrogato (REQUEST_QUERY). Chiunque può inviarlo: i controlli stanno in [PluginRequests]. */
class PluginReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        // Lo stesso avviso diretto al pacchetto raggiunge sia il receiver del manifest sia quello registrato: vale solo il primo, che ha il componente.
        if (i.component == null && i.`package` != null) return
        PluginRequests.offer(c, i, if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null)
    }
}
