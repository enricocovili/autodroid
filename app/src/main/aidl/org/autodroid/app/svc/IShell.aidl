package org.autodroid.app.svc;
interface IShell {
    void destroy() = 16777114;
    /** Prima riga: codice di uscita. Resto: output. */
    String exec(String cmd, int timeoutSec) = 1;
}
