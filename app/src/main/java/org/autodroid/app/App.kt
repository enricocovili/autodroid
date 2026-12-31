package org.autodroid.app

import android.app.Application
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

class App : Application() {
    override fun onCreate() {
        super.onCreate(); app = this
        // Il processo ":shell" di Shizuku non inizializza lo stato.
        if (getProcessName() != packageName) return
        Store.init(filesDir); org.autodroid.app.svc.Boot.init(this)
        org.autodroid.app.ui.applyLanguage()
        Magic.global = { Store.globals.value[it] }
        Magic.system = SystemValues::get
        org.autodroid.app.ui.systemMagicCatalog = { SystemValues.catalog }
        registerTriggers(); registerActions(); registerConstraints()
        Sources.start(this); Saved.recover(); AiSignIn.resume()
    }
    companion object { lateinit var app: App private set }
}
