package io.github.himanshujain112.skytaps.control

import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test

class IntentToolsTest {
    @Test fun storeUriUsesDetailsForPackagesAndSearchForNames() {
        assertEquals("market://details?id=com.whatsapp", IntentBuilders.storeUri("com.whatsapp"))
        assertEquals("market://search?q=Notion+Notes&c=apps", IntentBuilders.storeUri("Notion Notes"))
    }

    @Test fun settingsActionMapsCommonSubsections() {
        assertEquals(Settings.ACTION_WIFI_SETTINGS, IntentBuilders.settingsAction("wifi"))
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, IntentBuilders.settingsAction("Bluetooth"))
        assertEquals(Settings.ACTION_DISPLAY_SETTINGS, IntentBuilders.settingsAction("brightness"))
        assertEquals(Settings.ACTION_BATTERY_SAVER_SETTINGS, IntentBuilders.settingsAction("battery"))
        assertEquals(Settings.ACTION_SETTINGS, IntentBuilders.settingsAction("unknown"))
    }

    @Test fun webUrlValidationAllowsHttpAndHttpsOnly() {
        assertEquals("https://example.com", IntentBuilders.validatedWebUrl("example.com"))
        assertEquals("http://example.org/test", IntentBuilders.validatedWebUrl("http://example.org/test"))
        assertNull(IntentBuilders.validatedWebUrl("javascript:alert(1)"))
        assertNull(IntentBuilders.validatedWebUrl("not a url"))
    }

    @Test fun parsesAlarmTimesAndTimerDurations() {
        assertEquals(7 to 30, IntentBuilders.parseAlarmTime("07:30"))
        assertEquals(18 to 45, IntentBuilders.parseAlarmTime("6:45 pm"))
        assertEquals(0 to 0, IntentBuilders.parseAlarmTime("12:00 am"))
        assertNull(IntentBuilders.parseAlarmTime("25:00"))

        assertEquals(300, IntentBuilders.parseTimerSeconds("300"))
        assertEquals(330, IntentBuilders.parseTimerSeconds("5m 30s"))
        assertEquals(3600, IntentBuilders.parseTimerSeconds("1 hour"))
        assertNull(IntentBuilders.parseTimerSeconds("0"))
    }
}
