package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import io.github.himanshujain112.skytaps.chat.UserNotice
import java.net.URLEncoder

internal object IntentBuilders {
    fun storeUri(query: String): String {
        val clean = query.trim()
        if (clean.isEmpty()) return "market://search?q="
        val looksLikePackage = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$").matches(clean)
        return if (looksLikePackage) "market://details?id=${URLEncoder.encode(clean, "UTF-8")}"
        else "market://search?q=${URLEncoder.encode(clean, "UTF-8")}&c=apps"
    }

    fun settingsAction(section: String): String = when (section.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_")) {
        "wifi", "wi_fi", "internet" -> Settings.ACTION_WIFI_SETTINGS
        "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
        "display", "screen", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
        "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
        "battery", "power" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
        "storage", "space" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
        "apps", "applications", "manage_apps" -> Settings.ACTION_APPLICATION_SETTINGS
        "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
        "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        "airplane", "flight" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
        "network", "data", "mobile_data" -> Settings.ACTION_DATA_ROAMING_SETTINGS
        "hotspot", "tethering" -> Settings.ACTION_WIRELESS_SETTINGS
        "notifications", "notification" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
        "date", "time", "clock" -> Settings.ACTION_DATE_SETTINGS
        "language", "locale" -> Settings.ACTION_LOCALE_SETTINGS
        "security", "privacy" -> Settings.ACTION_SECURITY_SETTINGS
        "developer", "dev" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        "nfc" -> Settings.ACTION_NFC_SETTINGS
        else -> Settings.ACTION_SETTINGS
    }

    fun mapsUri(query: String): String = "geo:0,0?q=${URLEncoder.encode(query.trim(), "UTF-8")}"

    fun validatedWebUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val scheme = candidate.substringBefore("://").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = candidate.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (host.isBlank() || !host.contains('.')) return null
        return candidate
    }

    fun parseAlarmTime(spec: String): Pair<Int, Int>? {
        val clean = spec.trim().lowercase()
        val match = Regex("""^(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""").matchEntire(clean) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
        val meridiem = match.groupValues[3]
        if (minute !in 0..59) return null
        if (meridiem.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = when {
                meridiem == "am" && hour == 12 -> 0
                meridiem == "pm" && hour != 12 -> hour + 12
                else -> hour
            }
        } else if (hour !in 0..23) return null
        return hour to minute
    }

    fun parseTimerSeconds(spec: String): Int? {
        val clean = spec.trim().lowercase()
        clean.toIntOrNull()?.let { return it.takeIf { s -> s in 1..86_400 } }
        var total = 0
        var matched = false
        for (part in Regex("""(\d+)\s*(h|hr|hrs|hour|hours|m|min|mins|minute|minutes|s|sec|secs|second|seconds)""").findAll(clean)) {
            val value = part.groupValues[1].toIntOrNull() ?: continue
            matched = true
            total += when (part.groupValues[2].first()) {
                'h' -> value * 3600
                'm' -> value * 60
                else -> value
            }
        }
        return total.takeIf { matched && it in 1..86_400 }
    }
}

/** Direct Android intent launchers for fast, deterministic multi-step starts. */
internal object IntentTools {
    fun openStore(context: Context, query: String): String {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(IntentBuilders.storeUri(query)))
            .setPackage("com.android.vending")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(IntentBuilders.storeUri(query)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return when {
            launchSafe(context, intent) -> "Opened Play Store for ${query.trim()}."
            launchSafe(context, fallback) -> "Opened store page for ${query.trim()}."
            else -> throw UserNotice("Couldn’t open Play Store for ${query.trim()}.")
        }
    }

    fun openSettings(context: Context, section: String): String {
        val action = IntentBuilders.settingsAction(section)
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        if (launchSafe(context, intent)) return "Opened ${section.ifBlank { "Settings" }} settings."
        val root = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launchSafe(context, root)) return "Opened Settings."
        throw UserNotice("Couldn’t open Settings.")
    }

    fun openMaps(context: Context, query: String): String {
        val uri = Uri.parse(IntentBuilders.mapsUri(query))
        val maps = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val generic = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return when {
            launchSafe(context, maps) -> "Opened Maps for ${query.trim()}."
            launchSafe(context, generic) -> "Opened map search for ${query.trim()}."
            else -> throw UserNotice("No maps app could open that search.")
        }
    }

    fun openUrl(context: Context, rawUrl: String): String {
        val url = IntentBuilders.validatedWebUrl(rawUrl)
            ?: throw UserNotice("Enter a valid http or https web address.")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launchSafe(context, intent)) return "Opened $url."
        throw UserNotice("No browser could open that link.")
    }

    fun setAlarm(context: Context, spec: String, label: String = ""): String {
        val (hour, minute) = IntentBuilders.parseAlarmTime(spec)
            ?: throw UserNotice("Specify alarm time like 07:30 or 6:45 pm.")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(80))
        if (launchSafe(context, intent)) return "Alarm set for %02d:%02d.".format(hour, minute)
        throw UserNotice("Couldn’t set an alarm on this device.")
    }

    fun setTimer(context: Context, spec: String, label: String = ""): String {
        val seconds = IntentBuilders.parseTimerSeconds(spec)
            ?: throw UserNotice("Specify timer duration like 300 or 5m.")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(80))
        if (launchSafe(context, intent)) return "Timer started for ${seconds}s."
        throw UserNotice("Couldn’t start a timer on this device.")
    }

    private fun launchSafe(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
