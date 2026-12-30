# AutoDroid: feature plan

The name in `code` is the identifier saved in macros: **never rename it** after release.
The status is updated only after a real test: see [STATUS.md](STATUS.md).

## Phases

| Phase | Content |
|---|---|
| 1 | Everything Android allows with public APIs and normal or special permissions |
| 2 | Features that need Shizuku, root or a permission granted over ADB |
| 3 | Integrations with heavy dependencies or external services |

## Triggers

### Phase 1
- **Time:** `time` time and days, `month_day` day of the month, `interval`, `cron`, `sun` sunrise/sunset, `stopwatch`, `calendar`
- **Connectivity:** `wifi_state`, `wifi_ssid`, `bluetooth`, `network` network type, `vpn`, `airplane`, `hotspot`, `nfc_state`, `nfc_tag`, `ip_change`, `usb_device`
- **Web:** `webhook` local HTTP, `webhook_response` with a reply, `ntfy` webhook from the Internet through ntfy (self-hosted too), `mqtt`
- **Notifications:** `notification` received or removed, with filters, `notif_button`
- **Phone:** `sms`, `call_incoming`, `call_outgoing`, `call_active`, `call_ended`, `call_missed`, `sim_change`
- **Device:** `boot`, `battery_level`, `battery_temp`, `power`, `battery_saver`, `dock`, `dark_theme`, `torch`, `camera_used`, `setting_change`, `locale_time_change`
- **Screen:** `screen`, `unlock`, `rotation`, `orientation`, `dream`
- **Audio:** `headset`, `media_track`, `playback`, `mic_used`, `volume`, `ringer`, `dnd`, `media_button`
- **Sensors:** `shake`, `flip`, `proximity`, `light`, `sensor`, `steps`
- **Location:** `geofence`, `gps_state`
- **Apps:** `app_foreground`, `app_installed`, `app_enabled`
- **Interaction:** `ui_click`, `screen_text`, `keyboard`, `volume_key`, `fingerprint_gesture`, `clipboard`
- **User:** `manual`, `widget`, `tile`, `shortcut`, `floating_button`, `share`, `text_selection`, `link`, `intent`, `assistant`
- **Macros:** `variable`, `macro_finished`, `macro_error`, `macro_enabled`, `app_started`
- **Files:** `file_changed`, `photo_taken`

### Phase 2
`logcat`, `failed_login`, `shizuku_state`, `cell_tower`, `private_dns`

### Phase 3
`android_auto`, `beacon` Bluetooth beacon, `email_received` email received over IMAP, `hue`, `plugin_event` Tasker/Locale plugin, `scene_event`, `weather`

Covered by other blocks: Home Assistant (states and events, over MQTT and HTTP), Spotify (`media_track`).

## Actions

### Phase 1
- **Flow:** `if`, `while`, `do_while`, `repeat`, `foreach`, `break`, `continue`, `stop`, `parallel`, `group`, `wait`, `wait_until`, `wait_trigger`, `confirm`, `approve`
- **Artificial intelligence:** `ai_ask`, `ai_agent`
- **Web:** `http`, `webhook_reply`, `ntfy_send`, `mqtt_send`, `udp`, `open_url`, `ping`
- **Messages:** `sms_send`, `email_smtp`, `email_compose`, `whatsapp`, `telegram_bot`, `share_text`
- **Notifications:** `notify`, `notify_clear`, `notif_reply`, `notif_action`, `notif_dismiss`, `notif_list`, `toast`
- **Phone:** `call`, `call_answer`, `call_reject`, `speakerphone`, `contact_find`, `calendar_add`, `calendar_read`, `calendar_edit`, `calendar_delete`
- **Device:** `torch`, `vibrate`, `brightness`, `screen_timeout`, `auto_rotate`, `wallpaper`, `setting_system`, `keep_awake`, `alarm_set`, `alarm_dismiss`, `timer_set`, `timer_control`, `timer_read`
- **Screen and gestures:** `global_key`, `tap`, `long_press`, `swipe`, `click_text`, `type_text`, `read_screen`, `find_text`, `screenshot`
- **Audio:** `volume`, `ringer_mode`, `dnd`, `media_control`, `play_sound`, `sound_stop`, `speak`, `mic_mute`
- **Apps:** `app_launch`, `app_info`, `intent_send`, `apps_list`
- **User:** `dialog`, `dialog_input`, `dialog_choice`, `voice_input`, `overlay_text`, `overlay_hide`
- **Data:** `var_set`, `var_math`, `var_delete`, `array`, `json_parse`, `text_op`, `clipboard_set`, `clipboard_get`, `encrypt`, `javascript`
- **Files:** `file_write`, `file_read`, `file_op`, `file_list`
- **Location and sensors:** `location_get`, `location_share`, `sensor_read`
- **Macros:** `macro_run`, `macro_enable`, `macro_cancel`, `category_enable`, `log`, `log_clear`
- **Time:** `stopwatch_set`

### Phase 2
`wifi`, `bluetooth_toggle`, `mobile_data`, `airplane_set`, `hotspot_set`, `nfc_set`, `location_mode`, `battery_saver_set`,
`dark_theme_set`, `screen_power`, `app_stop`, `app_enable`, `app_clear`, `shell`, `reboot`, `setting_secure`, `font_scale`, `display_density`

### Phase 3
- **Camera and microphone:** `photo_take`, `video_record`, `audio_record`
- **Images and language:** `ocr`, `qr_read`, `qr_create`, `translate`, `transcribe`
- **Connections:** `weather_get`, `hue_set`, `plugin_run` Tasker/Locale plugin
- **Custom scenes:** `scene_show`, `scene_hide`

## Constraints

### Phase 1
- **Logic:** `and`, `or`, `xor`, `not`, `compare`, `expression`
- **Time:** `time_range`, `weekday`, `day_of_month`, `month`, `sun_range`, `uptime`, `calendar_busy`
- **Connectivity:** `wifi`, `bluetooth`, `network`, `vpn`, `airplane`, `nfc`, `ip`, `roaming`, `hotspot`
- **Device:** `battery`, `battery_temp`, `power`, `battery_saver`, `dark_theme`, `torch`, `setting`, `usb_device`
- **Screen:** `screen`, `locked`, `orientation`, `auto_rotate`, `brightness`, `keyboard`
- **Audio:** `headset`, `music`, `volume`, `ringer`, `dnd`, `mic_used`, `speakerphone`
- **Sensors and location:** `light`, `proximity`, `facing`, `sensor`, `location`, `gps`
- **Apps and notifications:** `app_foreground`, `app_installed`, `app_enabled`, `notification`
- **Phone:** `call_state`, `sim`
- **Macros:** `macro_enabled`, `macro_running`, `macro_recent`, `trigger_fired`, `variable`, `mqtt_value`

### Phase 2
`shizuku`, `root`, `cell_tower`

### Phase 3
`stopwatch`, `android_auto`, `plugin_state`, `scene_shown`

## Possible future improvements

- **Wear OS:** triggers and actions on a watch. Left out for now (decided on 30/12/2026). The usual way to talk to a watch, the Data Layer, needs Google Play Services, which rule 7 does not allow as a requirement. A direct Bluetooth link would avoid it, but it needs a separate watch app and a watch to test on.

## Android limits to state in the app

- **Wi-Fi, Bluetooth, mobile data, airplane mode:** normal apps can no longer switch them silently. Shizuku or root is needed; without them, the system panel opens.
- **WhatsApp:** there is no public API for personal accounts. Two ways: reply to a received notification, or open the chat with the text ready and press Send through accessibility, with the phone unlocked.
- **Clipboard:** it can be read in the background only with workarounds; the trigger will be limited.
- **Webhooks from the Internet:** the phone cannot be reached from outside. AutoDroid uses ntfy, which is open source and can be self-hosted.
- **Locked screen:** gestures never bypass the lock.

## Project rules

1. A block is a single entry in the registry (`Def`): the interface, the summary and the list of permissions are generated from it.
2. Every system listener is active only if at least one enabled macro uses it.
3. External text (notifications, SMS, webhooks) is data: never pasted into expressions or shell commands without quoting.
4. Imported macros start disabled. Credentials never end up in exports.
5. The HTTP server is off until it is enabled, and requires a random token.
6. Every error goes to the log with the name of the macro and of the block.
7. No telemetry and no mandatory Google service.

## Division of work

Phases 1 to 3:

| Area | Files |
|---|---|
| Orchestrator | shared contracts, manifest, merging, tests on the Pixel |
| Subagent A | triggers, sources, services, HTTP server, MQTT, ntfy, widget and quick settings tile |
| Subagent B | actions, constraints, system values, SMTP, dialogs, overlays |
| Subagent C | interface: macro list, editor, picker, variables, log, permissions, ready-made templates |

## Rules for tests on phones

- Test phone: Xiaomi Mi MIX 2, Android 11. The Pixel 10a (Android 17) is a personal phone: give notice first, do not replace the list of accessibility services and do not use `uiautomator`, which disconnects them. Only the orchestrator runs the tests.
- **No root:** do not use `su`, do not grant root to the app and do not test features that need it.
- Phase 2 actions stay marked as "not tested" until there is a real test.
- No real SMS, calls or messages. Apps and services already on the phone stay as they are.
