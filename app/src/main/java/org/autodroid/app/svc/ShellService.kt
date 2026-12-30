package org.autodroid.app.svc

import org.autodroid.app.engine.Shell

/** Eseguito da Shizuku in un processo separato con uid shell (2000). Non usare Context qui. */
class ShellService : IShell.Stub() {
    override fun destroy() { System.exit(0) }
    override fun exec(cmd: String, timeoutSec: Int): String = Shell.runProcess(listOf("sh", "-c", cmd), timeoutSec, 200_000 /* oltre, la risposta supera il limite di Binder */).let { "${it.code}\n${it.out}" }
}
