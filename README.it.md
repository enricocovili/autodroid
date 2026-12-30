# AutoDroid

[English](README.md) · Italiano

Automazione per Android, libera e senza pubblicità né telemetria. Una macro unisce **trigger** (cosa la avvia), **vincoli** (quando può partire) e **azioni** (cosa fa il telefono).

- 101 trigger, 136 azioni, 68 vincoli, con cicli, condizioni, variabili, JavaScript e testo magico
- **Assistente vocale** facoltativo: parli e il telefono esegue (appuntamenti, torcia, timer, chiamate, messaggi, app, le tue macro), dal widget, tenendo premuta la linea in basso o come assistente predefinito
- Webhook in arrivo sulla rete locale o da Internet tramite ntfy, richieste HTTP, MQTT, email SMTP
- Lettura delle notifiche, WhatsApp, SMS, controllo dello schermo tramite accessibilità
- Intelligenza artificiale facoltativa, con Claude o un modello sul proprio computer (Ollama): dati strutturati, agente con strumenti scelti da te, approvazione prima di agire
- Storico delle esecuzioni con i dati ricevuti e prodotti da ogni blocco, e ripetizione con gli stessi dati
- Foto, video e registrazioni audio, lettura del testo nelle immagini, codici QR, traduzione e trascrizione
- Finestre personalizzate (scene) con il loro editor
- Email in arrivo, meteo, Philips Hue, beacon Bluetooth, Android Auto, plugin di Tasker e Locale
- Shizuku o root facoltativi per ciò che Android vieta alle app normali
- Italiano e inglese, tema chiaro e scuro, Android 10 o successivo

Progetto in sviluppo: [cosa è stato provato davvero](docs/STATUS.md) · [piano delle funzionalità](docs/PLAN.md)

## Compilare

Servono JDK 21 e l'SDK Android 37. `build.sh` li cerca in `.toolchain/jdk` e `.toolchain/sdk`, così nulla finisce nella cartella home.

```sh
./build.sh :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Sicurezza

- Le macro importate restano disattivate finché non le attivi, e prima vedi quelle che inviano dati o eseguono codice.
- Le esportazioni non contengono credenziali.
- Il server webhook è spento all'inizio e richiede un token. Non è cifrato: usalo solo su reti fidate.
- Root è spento all'inizio.
- L'AI riceve solo il testo indicato nel blocco. Un agente può usare solo gli strumenti che gli metti dentro e riempire solo i valori `{ai=…}`; di norma chiede conferma.
- L'assistente vocale invia al servizio AI scelto la richiesta e ciò che gli chiedi di leggere. Chiamate e messaggi partono solo dopo la tua conferma; dopo aver letto notifiche o calendario, chiede conferma per ogni azione.
- Traduzione e trascrizione inviano il testo o l'audio al server che scegli tu, o al servizio AI configurato. La lettura del testo nelle immagini avviene sul telefono.
- Il meteo invia a Open-Meteo la posizione arrotondata a circa 1 km.
- Le registrazioni mostrano sempre una notifica e hanno una durata massima.
- Le impostazioni dei plugin possono contenere password, quindi non entrano nelle esportazioni.
- Lo storico delle esecuzioni può contenere messaggi: resta sul telefono, non entra nelle esportazioni e si può spegnere.

## Struttura

| Cartella | Contenuto |
|---|---|
| `core/` | Modello, salvataggio, espressioni, testo magico, importazione |
| `engine/` | Motore, cataloghi di trigger, azioni e vincoli, ascoltatori, client e server di rete senza librerie esterne |
| `svc/` | Servizi Android, widget, riquadri rapidi |
| `ui/` | Interfaccia Compose |

Per aggiungere un blocco basta una voce nel catalogo: modulo, riepilogo e permessi si generano da lì.

## Licenza

[MIT](LICENSE). I componenti inclusi mantengono la propria licenza: l'elenco completo è in [NOTICE](NOTICE), i testi sono in [app/src/main/assets/licenses](app/src/main/assets/licenses) e nell'app, in Impostazioni > Licenze open source.
