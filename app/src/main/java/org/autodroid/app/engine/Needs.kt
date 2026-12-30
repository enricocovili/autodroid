package org.autodroid.app.engine

import android.Manifest.permission as P
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.svc.*

/** Stato e modalità di concessione di ogni accesso. */
object Needs {
    fun title(n: Need) = when (n) {
        Need.NOTIF -> tr("Mostrare notifiche", "Show notifications"); Need.LISTENER -> tr("Accesso alle notifiche", "Notification access")
        Need.A11Y -> tr("Servizio di accessibilità", "Accessibility service"); Need.OVERLAY -> tr("Mostra sopra altre app", "Display over other apps")
        Need.WRITE_SETTINGS -> tr("Modifica impostazioni di sistema", "Modify system settings"); Need.DND -> tr("Accesso a Non disturbare", "Do Not Disturb access")
        Need.LOCATION -> tr("Posizione", "Location"); Need.BG_LOCATION -> tr("Posizione in background", "Background location")
        Need.SMS_RX -> tr("Ricezione SMS", "Receive SMS"); Need.SMS_TX -> tr("Invio SMS", "Send SMS"); Need.PHONE -> tr("Stato telefono e registro chiamate", "Phone state & call log")
        Need.CALL -> tr("Effettuare chiamate", "Make calls"); Need.CONTACTS -> tr("Contatti", "Contacts"); Need.CALENDAR -> tr("Calendario", "Calendar")
        Need.BT -> tr("Dispositivi Bluetooth", "Bluetooth devices"); Need.USAGE -> tr("Accesso ai dati di utilizzo", "Usage access")
        Need.FILES -> tr("Accesso a tutti i file", "All files access"); Need.IMAGES -> tr("Foto", "Photos"); Need.STEPS -> tr("Attività fisica", "Physical activity")
        Need.SHELL -> tr("Shizuku o root", "Shizuku or root"); Need.SECURE -> tr("Impostazioni protette (una volta via ADB o Shizuku)", "Secure settings (once via ADB or Shizuku)")
        Need.LOGS -> tr("Lettura log di sistema (via ADB o Shizuku)", "Read system logs (via ADB or Shizuku)")
        Need.HTTP -> tr("Server HTTP attivo", "HTTP server enabled"); Need.MQTT -> tr("Broker MQTT configurato", "MQTT broker configured"); Need.SMTP -> tr("Account email SMTP configurato", "SMTP email account configured")
        Need.AI -> tr("Servizio AI configurato", "AI service configured")
        Need.FG_APP -> tr("Rilevare l’app aperta (dati di utilizzo o accessibilità)", "Detect the open app (usage access or accessibility)"); Need.ADMIN -> tr("Amministratore del dispositivo", "Device administrator")
        Need.CAMERA -> tr("Fotocamera", "Camera"); Need.MIC -> tr("Microfono", "Microphone"); Need.IMAP -> tr("Account email IMAP configurato", "IMAP email account configured"); Need.HUE -> tr("Bridge Philips Hue collegato", "Philips Hue bridge connected")
    }

    /** Permessi runtime da chiedere con RequestMultiplePermissions. Vuoto = usare [intent] o [adb]. */
    fun permissions(n: Need): List<String> = when (n) {
        Need.NOTIF -> if (Build.VERSION.SDK_INT >= 33) listOf(P.POST_NOTIFICATIONS) else emptyList()
        Need.LOCATION -> listOf(P.ACCESS_FINE_LOCATION, P.ACCESS_COARSE_LOCATION); Need.BG_LOCATION -> listOf(P.ACCESS_BACKGROUND_LOCATION)
        Need.SMS_RX -> listOf(P.RECEIVE_SMS, P.READ_SMS); Need.SMS_TX -> listOf(P.SEND_SMS); Need.PHONE -> listOf(P.READ_PHONE_STATE, P.READ_CALL_LOG, P.ANSWER_PHONE_CALLS)
        Need.CALL -> listOf(P.CALL_PHONE); Need.CONTACTS -> listOf(P.READ_CONTACTS); Need.CALENDAR -> listOf(P.READ_CALENDAR, P.WRITE_CALENDAR)
        Need.BT -> if (Build.VERSION.SDK_INT >= 31) listOf(P.BLUETOOTH_CONNECT, P.BLUETOOTH_SCAN) else emptyList()
        Need.IMAGES -> listOf(if (Build.VERSION.SDK_INT >= 33) P.READ_MEDIA_IMAGES else P.READ_EXTERNAL_STORAGE); Need.STEPS -> listOf(P.ACTIVITY_RECOGNITION)
        Need.CAMERA -> listOf(P.CAMERA); Need.MIC -> listOf(P.RECORD_AUDIO)
        else -> emptyList()
    }

    fun intent(n: Need): Intent? {
        val pkg = Uri.parse("package:${BuildConfig.APPLICATION_ID}")
        return when (n) {
            Need.LISTENER -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS); Need.A11Y -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            Need.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg); Need.WRITE_SETTINGS -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg)
            Need.DND -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS); Need.USAGE, Need.FG_APP -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            Need.ADMIN -> Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(BuildConfig.APPLICATION_ID, AdminReceiver::class.java.name))
            Need.FILES -> if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg) else null
            else -> if (permissions(n).isNotEmpty()) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg) else null
        }
    }
    /** Permessi concedibili solo con `pm grant` (ADB, Shizuku o root). */
    fun adbPermission(n: Need): String? = when (n) { Need.SECURE -> P.WRITE_SECURE_SETTINGS; Need.LOGS -> P.READ_LOGS; else -> null }

    fun ok(c: Context, n: Need): Boolean = when (n) {
        Need.LISTENER -> c.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(ComponentName(c, NotifService::class.java))
        Need.A11Y -> A11yService.instance != null || Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(":").any { ComponentName.unflattenFromString(it) == ComponentName(c, A11yService::class.java) }
        Need.OVERLAY -> Settings.canDrawOverlays(c); Need.WRITE_SETTINGS -> Settings.System.canWrite(c)
        Need.DND -> c.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        Need.USAGE -> c.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
        Need.FG_APP -> ok(c, Need.A11Y) || ok(c, Need.USAGE)
        Need.ADMIN -> c.getSystemService(DevicePolicyManager::class.java).isAdminActive(ComponentName(c, AdminReceiver::class.java))
        Need.FILES -> Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        Need.SHELL -> Shell.privileged()
        Need.SECURE, Need.LOGS -> c.checkSelfPermission(adbPermission(n)!!) == PackageManager.PERMISSION_GRANTED
        Need.HTTP -> Store.setting("http_on") == "true"; Need.MQTT -> Store.setting("mqtt_host").isNotBlank(); Need.SMTP -> Store.setting("smtp_host").isNotBlank(); Need.AI -> Ai.ready
        Need.IMAP -> Store.setting("imap_host").isNotBlank(); Need.HUE -> Store.setting("hue_token").isNotBlank() && Store.setting("hue_host").isNotBlank()
        else -> permissions(n).all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    fun missing(c: Context, m: Macro): Set<Need> = m.needs().filterNotTo(LinkedHashSet()) { ok(c, it) }
}
