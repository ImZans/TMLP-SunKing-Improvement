package app.com.tmlpocket.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherDefaultsTest {
    @Test fun newAndLegacyProfilesUseDarkTerraria() {
        for (value in listOf(null, "", "tml", "liquid", "obsolete")) {
            assertEquals("tml", resolveLauncherThemeStyle(value))
            assertEquals("dark", resolveLauncherThemeMode(value))
        }
    }

    @Test fun explicitAppearanceIsPreserved() {
        for (style in listOf("default", "tml")) assertEquals(style, resolveLauncherThemeStyle(style))
        for (mode in listOf("system", "light", "dark")) assertEquals(mode, resolveLauncherThemeMode(mode))
    }
}
