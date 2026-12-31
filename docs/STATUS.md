# Test status

Version 0.2.0, updated on 31/12/2026. All three phases of the [plan](PLAN.md) are written: **101 triggers, 141 actions, 68 constraints**. Wear OS was left out by choice.
"Written" does not mean "tested": each section below says what was really tried.

Test phone: Xiaomi Mi MIX 2, LineageOS, Android 11 (API 30), **without root and without Shizuku**.

## After 0.2.0, not released yet

**Reading aloud**, written and tested on 31/12/2026. A screen in Settings with speed and female or male voice for each language, used by the `speak` block and by the assistant; the block can also ask for a female or male voice. The voices are those of the phone's speech engine: AutoDroid adds none.

- **On the Pixel 10a with Google's engine:** list of voices, previews on the phone and online, speed, link to Android's settings, the block with female, male and saved voice, in Italian and English.
- **Female or male:** Android does not say. For Google's voices AutoDroid has a list; for the others it measures the pitch of a silent sample. On 32 Google voices the measure agreed with the list, except for two Indonesian ones swapped in the list. A very deep female voice can still be taken for a male one.
- **Not tested:** the assistant's spoken replies with a chosen voice, other speech engines, a saved online voice without network.

## New in 0.2.0

Written and tested on 31/12/2026. 344 automatic tests run on the PC without failures; tried on the Pixel 10a with Android 17 where stated.

**Works on the phone**

- **Update from 0.1.0:** macros, AI service, key and model are kept, and the services restart by themselves.
- **Icon:** launcher, app info and status bar. In the notification shade Android kept showing the old icon from its cache.
- **"Pick on map"** for a geofence: tapping, dragging, current location, radius circle and slider. With AutoDroid's network blocked, a message with "Retry" appears after about 15 seconds, then the map recovers.
- **"Open in maps":** the system's choice of maps app, Google Maps and OpenStreetMap in the browser; also next to variables and in the data of a tested block.
- **`location_get`:** the dictionary with the two new links.
- **AI services:** the list, a wrong OpenAI key (clear error, key masked by the service), and an "Advanced" server simulated on the PC (address completed, models listed). With Claude Haiku 5.5, the free check and one typed question to the assistant.

**Only on the PC, with simulated servers:** requests and answers of OpenAI, OpenRouter, Gemini, DeepSeek, Mistral and Groq, tools and structured data included. No real account was used.

**Not tested**

- **Signing in with OpenRouter or with a ChatGPT plan** (experimental): never tried with a real account. OpenAI documents it for open source apps, but does not mention Android. Signing in with a Claude subscription is not offered, because Anthropic does not allow it in other apps.
- **Map:** pinch and double tap to zoom, landscape, the screen reader, a denied location permission, a phone without a maps app or browser.
- **`geofence_link`, `geofence_link_google`, `location_share`** with the new map choice.
- **Themed icon**, quick settings tiles and macro widget with the new icon.
- **LM Studio, llama.cpp and vLLM** as real servers.

The map comes from openstreetmap.org, which sees the area viewed. It is downloaded only while the map is open and stops at 85° of latitude.

## Tested on the phone and working

- **Triggers:** `interval`, `cron`, `webhook`, `webhook_response`, `notification` (received and removed), `battery_level`, `power`, `screen`, `unlock`, `torch`, `volume`, `ringer`, `dnd`, `playback`, `dark_theme`, `rotation`, `setting_change`, `app_foreground`, `ui_click`, `screen_text`, `keyboard`, `clipboard`, `tile`, `floating_button`, `share`, `link`, `intent`, `variable`, `macro_finished`, `macro_error`, `app_started`, `file_changed`, `photo_taken`. Battery and charger with simulated values.
- **Actions:** flow (`if`, `wait`, `wait_trigger`, `confirm`), variables, lists, JSON, text, encryption, JavaScript, files, `http` (including HTTPS and rejection of invalid certificates), `ping`, `webhook_reply`, notifications, `toast`, `torch`, `vibrate`, `volume`, `ringer_mode`, `dnd`, `play_sound`, `brightness`, `screen_timeout`, `overlay_text`, `read_screen`, `find_text`, `click_text`, `tap`, `swipe`, `global_key`, `screenshot`, `app_launch`, `app_info`, `apps_list`, `clipboard_set`, `clipboard_get`, `dialog_input`, `dialog_choice`, `sensor_read`, `shell` without privileges.
- **Service:** it stays active after the app is closed from recents. At rest, with 7 macros and accessibility on: no measurable CPU time in 30 seconds and no wakelock.

## Tested on Android 17

Pixel 10a, without root and without Shizuku, on 29/12/2026. A short test, with harmless macros only.

- **First start:** notification request and battery exemption through the system dialogs.
- **Actions:** variables, JSON, encryption, JavaScript, files, `http`, `ping`, `torch`, `vibrate`, `sensor_read`, `notify`, `overlay_text`, `global_key` and `app_launch` **from the background**.
- **Triggers:** `webhook`, `interval`, `cron`, `notification`, `torch`, `intent`, `app_foreground`, `screen`, `macro_finished`, `macro_error`.
- **In the background:** the service stays active after the app is closed from recents and restarts by itself after an app update. With the screen off, while charging, intervals, cron, notifications and waits work.
- **Coexistence:** the other accessibility services stay connected.
- **Constraints:** 58 out of 64 match the real state of the phone. Left out: logic groups and comparisons (covered by the tests on the PC), `mqtt_value`, `root`.
- **Reading data:** contacts, calendar, current notifications, installed apps, location. Checked only that reading succeeds.
- **Other actions:** `volume`, `dnd`, `speak` and `play_sound` at zero volume, `setting_secure`, `shell` as an app, `notify_clear`, `notif_dismiss`, `ntfy_send`, HTTPS.
- **Other triggers:** `volume`, `ringer`, `dnd`, `playback`, `setting_change`, `gps_state`, `ntfy`, `file_changed`, notification removed.
- **Defects found and fixed:** "Phone started" fired after a forced stop (new in Android 15); 10 seconds of needless wake time after long waits; `file_changed` did not follow a folder created or recreated after the macro had started.
- **Gestures:** `shake`, `flip`, `proximity`, `volume_key` (short and long), `steps`, `clipboard`, `keyboard`, `photo_taken`; `boot` after a real restart, only once.
- **Screen and windows:** `confirm`, `dialog_choice`, `dialog_input`, `click_text`, `find_text`, `type_text`, `read_screen`, `screenshot`.
- **WhatsApp:** `contact_find` and `whatsapp` with automatic sending, a real message sent to one contact.
- **Email with Gmail:** `email_compose` prepares the message, but Send must be pressed by hand. Gmail's compose screen cannot be read and ignores taps from accessibility services. Automatic sending needs `email_smtp`, not yet tested with a real server.
- **Not tested here:** real SMS and calls, `email_smtp`, Shizuku, device administrator, Bluetooth connection.
- **Long test (29-30/12/2026):** 80 runs at fixed times and 80 at intervals, none skipped, maximum deviation about 1 second; a 20-minute wait was exact. On battery, about 100 minutes in a row in deep power saving; from 00:20 the phone was charging, so a whole night on battery is still to be tested.

## Phase 3

Written on 30/12/2026. 290 automatic tests run on the PC without failures. Tested on the Pixel 10a with Android 17 where stated.

**Works on the phone**

- **`photo_take`, `audio_record`, `video_record`:** both cameras, from the background and with the phone locked and the screen off; stop by an action, by maximum duration and by cancelling the macro; a macro in "Restart" mode starts a new recording as soon as the old file is closed; a recording interrupted by killing the app is recovered.
- **`photo_take` with "No window or sound"** (30/12/2026): after a wrong PIN the front camera takes the picture while the PIN page stays open. It uses the camera access Android gives to the accessibility service while the screen is on; otherwise it opens the usual window and logs a warning. Android's green camera dot cannot be hidden.
- **`location_mode` and `location_get`:** location turned on from off with the secure settings permission, fix in about 3 seconds.
- **Scenes** (`scene_show`, `scene_hide`, `scene_event`, `scene_shown`): text that updates live, text field, password, switch, slider, buttons, image, web page, Back, closing by timeout, keyboard. The typed password does not appear in the log or in the run history. On a locked phone the action stops with a clear error.
- **`stopwatch_set`, `stopwatch` trigger, `{stopwatch=}` and `{stopwatch_time=}`.**
- **`qr_create`, `qr_read`** (reading the image just created).
- **`weather_get`** with real Open-Meteo data. For the `weather` trigger only the alarm was checked, not a real firing.
- **`android_auto` constraint:** reads "disconnected".
- **`file_op`** on the `content://` addresses returned by photos, recordings and QR codes. It deletes one gallery file at a time, never a whole collection.
- **`ocr`** in Italian, with the language downloaded by the app: clean, photo-like (tilted, blurred, noisy) and rotated pictures read without errors in under half a second; also a cropped line, a blank picture and a missing language. The pictures were generated on the PC: a real photo of a document is still to be tried.

**On the phone, but with a simulated server:** `translate`, `transcribe`.

**Only on the PC, with simulated servers or data**

- **`email_received`:** no real mailbox yet. Outlook.com and Microsoft 365 no longer accept password sign-in, so they cannot be used.
- **Philips Hue** (`hue_set`, `hue`): no real bridge yet.
- **`plugin_run`, `plugin_event`, `plugin_state`:** no real Tasker/Locale plugin yet.
- **`beacon`, `android_auto` trigger:** no beacon or car yet.

**Never run:** flash, the scene editor, the "Stop" button in the recording notification.

**Known limits**

- **Beacons:** staying near a beacon costs battery. With the phone asleep the exit can arrive some minutes late.
- **Hue:** a connection that drops without notice while the phone sleeps is replaced within about 15 minutes. A button pressed in that time is lost.
- **Email and weather:** checks use inexact alarms, which Android can delay by some minutes. With the place left empty, the weather trigger needs location "all the time".
- **Scenes:** they never appear over the lock screen. "Full screen" leaves the system bars visible.
- **Plugins:** exporting a macro removes the plugin settings, because they can contain passwords: they must be configured again.

**Code review:** two independent reviews found 19 defects, none critical, all fixed. The most important ones: a restarted macro failed to record again; short server errors could skip an email for good; a password typed in "Ask for text" could reach an AI agent; a beacon in range kept the phone awake; a complete recording could be deleted if Android refused to publish it.

**Licences:** full texts and authors are in the app (Settings > Open source licences) and in [NOTICE](../NOTICE). The free Open-Meteo service is for non-commercial use only.

## Voice assistant and widget

Written on 30/12/2026, tested on the Pixel 10a with Android 17 and the real Claude Haiku 5.5.

- **Works on the phone:** torch on and off, event created on the right day ("next Thursday at 3 pm"), an SMS stopped at the confirmation and cancelled, agenda for today, opening from the default assistant entry point and from the widget, widget added from the app, torch button that follows the real state.
- **Holding the line at the bottom:** the hold is recognised, and taps and the swipe to Home keep working. While Circle to Search is on, it takes the gesture; the final version, which opens when the finger is lifted, is still to be tried with Circle to Search off.
- **Only on the PC, with a simulated service:** every tool builds a valid block, wrong values are refused, calls and messages always ask, every action asks after reading notifications or the calendar, missing permissions, errors, long conversations.
- **To be tested:** requests and answers spoken aloud (the tests used typed text and suggestions), real calls and messages, the 4×1 and 1×1 sizes of the widget, Android versions before 12.
- **Added on 30/12/2026 and tried on the Pixel with typed requests:** the voice stops on a touch, Home, Back and when the notifications are pulled down; time left on a timer, cancelling one of two timers by name, cancelling the only one, resuming all; alarms turned off by time, by name and as "next"; events moved and deleted, single, one date of a series and a whole series.
- **Confirmations by voice:** the question is read aloud, then the microphone opens. Only a clear yes ("yes", "I confirm", "confermo") goes ahead, any no cancels, anything else asks again, and the buttons keep working. On the phone the question was read and the microphone opened; the answers were typed, not spoken.
- **Added but not tried on the phone:** the voice stopping with its macro, stopping, enabling or disabling macros, dismissing notifications, hanging up, stopping sounds.
- **Known limits:** Android has no way to stop a running timer from another app, so AutoDroid presses the buttons of the Clock: those of its notification for the only timer or for all of them (needs notification access), those of its Timers screen for one of several (needs the accessibility service). Labels are recognised in English and Italian. The clock only turns off alarms due in the next 24 hours, for a repeating alarm it skips only the next ring, and it matches names letter by letter. Android reveals only the next alarm, so turning off a later one cannot be confirmed. In a repeating event a change applies only to that occurrence; right after a change the calendar may hide the other dates for a few seconds.

## Artificial intelligence and run history

Written on 29/12/2026. Tested on the PC and, for the blocks, on the Pixel 10a with Android 17, first locked and then unlocked. The AI service was **simulated**: no test with Claude or with a real Ollama, except where stated below.

- **On the phone:** the template "Impegni da WhatsApp al calendario" (appointments from WhatsApp to the calendar) with simulated notifications (message without dates not sent to the AI, message with a date but no appointment, approval refused, approval accepted with the event created); `ai_ask` with free text; `ai_agent` with a tool approved and refused; service error and unreachable service; data recorded for each block; the template "Condividi con l'agente" (share with the agent) with a shared text and a refused tool.
- **Screens checked on the phone:** AI settings (Claude and Ollama, connection check), flow editor, configuration of `ai_ask` and `ai_agent`, testing a block with the data of the last run, history, details and "Repeat".
- **On the PC only:** the form of the requests to Claude, reply checks, retries, history limits, filter for messages without dates.
- **Tested with Claude Haiku 5.5 and real WhatsApp:** approval pressed by hand, event created in the calendar.
- **Fixed on 30/12/2026, to be tested again on the phone:** a message with a day but no time ("tomorrow evening") lost the day too, and the macro stopped without a warning.
- **To be tested:** Telegram and Signal notifications.
- **Known limit:** if Android closes AutoDroid while a macro is waiting for an approval, the request expires.

## Code review

An independent review found 19 main defects: fixed, with regression tests where they can be reproduced on the PC. The most important ones: a slow constraint blocked every macro, "None of these" was true if the constraint failed with an error, "Run in parallel" could not be stopped, a variable just saved was lost if the app was closed, shared files could not be read, some credentials stayed in exports.

Remaining limits:

- **Sensors with the screen off:** shake, flip, light and generic sensors need the dedicated option, which uses more battery.
- **MQTT with the phone asleep:** the connection may drop and resume only when the phone wakes up.
- **Without the battery exemption** Android delays short intervals when the phone is idle.
- **NFC tags with a web address:** Android normally opens them in the browser.

## Not tested

- **Everything that needs Shizuku or root:** Wi-Fi, mobile data, airplane mode, hotspot, NFC, stopping and blocking apps, restart, secure settings, `logcat`.
- **Real sending:** SMS, calls, Telegram. SMTP and MQTT were checked only with simulated servers on the PC.
- **Reading aloud** on the Xiaomi, which has no TTS engine: the error is reported correctly.
- **Location and geofences:** location was off on the test phone.
- **Physical gestures:** fingerprint, NFC, headphones, USB.
- **Android 12 and later:** see "Tested on Android 17". Bluetooth and a phone left idle for a long time off the charger remain.
