# AutoDroid

English · [Italiano](README.it.md)

Free automation for Android, with no ads and no telemetry. A macro joins **triggers** (what starts it), **constraints** (when it may run) and **actions** (what the phone does).

- 101 triggers, 136 actions and 68 constraints, with loops, conditions, variables, JavaScript and magic text
- Optional **voice assistant**: speak and the phone does it (events, torch, timers, calls, messages, apps, your own macros). Open it from the widget, by holding the line at the bottom of the screen, or as Android's default assistant
- Incoming webhooks on the local network or from the Internet through ntfy, HTTP requests, MQTT, SMTP email
- Notifications, WhatsApp, SMS, and screen control through accessibility
- Optional AI, with Claude or a model on your own computer (Ollama): structured data, an agent limited to the tools you give it, approval before acting
- Run history with the data each block received and produced, and replay with the same data
- Photos, video and audio recording, text recognition in images, QR codes, translation and transcription
- Custom windows (scenes) with their own editor
- Incoming email, weather, Philips Hue, Bluetooth beacons, Android Auto, Tasker and Locale plugins
- Optional Shizuku or root for what Android denies to normal apps
- English and Italian, light and dark theme, Android 10 or later

The project is under development: [what has really been tested](docs/STATUS.md) · [feature plan](docs/PLAN.md). Comments in the code are in Italian.

## Build

You need JDK 21 and the Android 37 SDK. `build.sh` looks for them in `.toolchain/jdk` and `.toolchain/sdk`, so nothing ends up in your home folder.

```sh
./build.sh :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Voice assistant

1. In Settings > Artificial intelligence, connect Claude with your own API key, or an Ollama server.
2. In Settings > Voice assistant, add the widget or turn on "Hold the line at the bottom".
3. Holding the line needs gesture navigation and AutoDroid's accessibility service. On phones with Circle to Search, turn off "Hold handle to search" in Android settings, because it uses the same gesture.

Wi-Fi, Bluetooth, mobile data and airplane mode can be switched directly only with Shizuku or root. Otherwise the assistant opens the right system screen.

## Security and privacy

- Imported macros stay off until you turn them on, and you first see which ones send data or run code.
- Exports contain no credentials.
- The webhook server is off at first and requires a token. It is not encrypted: use it only on networks you trust.
- Root is off at first.
- AI blocks only send the text you set. An agent can only use the tools you put inside it and fill in only the `{ai=…}` values, and normally asks for confirmation.
- The voice assistant sends your request, and what you ask it to read, to the AI service you chose. Calls and messages only go out after you confirm. After it has read notifications or the calendar, it asks before every action, because that text may have been written by someone else.
- Speech is recognised on the phone when the language is downloaded, otherwise by Android's default speech recognition.
- Translation and transcription send the text or audio to the server you choose, or to the AI service. Text recognition in images runs on the phone.
- Weather sends Open-Meteo your location rounded to about 1 km.
- Recordings always show a notification and have a maximum duration.
- Plugin settings may contain passwords, so they are left out of exports.
- The run history may contain messages: it stays on the phone, is left out of exports and can be turned off.

## Structure

| Folder | Content |
|---|---|
| `core/` | Model, storage, expressions, magic text, import, assistant tools |
| `engine/` | Engine, catalogues of triggers, actions and constraints, listeners, network clients and server without external libraries |
| `svc/` | Android services, widgets, quick tiles |
| `ui/` | Compose interface |

Adding a block takes one entry in the catalogue: its form, summary and permissions are generated from there.

## Licence and credits

AutoDroid is released under the [MIT licence](LICENSE). The components it includes keep their own:

| Component | Licence |
|---|---|
| AndroidX, Jetpack Compose, Material icons, Kotlin libraries | Apache 2.0 |
| Tesseract4Android, Tesseract OCR | Apache 2.0 |
| ZXing core, Guava, Dagger, annotation libraries | Apache 2.0 |
| Rhino (JavaScript) | MPL 2.0, with parts under BSD-3-Clause and MIT |
| Shizuku API, Checker Framework qualifiers | MIT |
| Leptonica | BSD-2-Clause |
| libyuv (inside CameraX) | BSD-3-Clause |
| libpng | PNG Reference Library License 2 |
| libjpeg | IJG |
| Barlow typeface | SIL OFL 1.1 |

Authors and notices are in [NOTICE](NOTICE), full texts in [app/src/main/assets/licenses](app/src/main/assets/licenses) and in the app under Settings > Open source licences.

Weather data by [Open-Meteo.com](https://open-meteo.com), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Its free service is for non-commercial use only.
