package dev.questshelf.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class SystemScreenTextTest {

    @Test
    fun aMissingInstallScreenSaysWhatToDoInstead() {
        val text = systemScreenProblem(SystemScreen.InstallUnknownApps, "dev.questshelf")
        assertTrue(text, text.startsWith("The \"Install unknown apps\" screen could not be opened"))
        assertTrue(text, text.endsWith("adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow"))
    }

    @Test
    fun aMissingUsageAccessScreenSaysItIsOptionalAndWhatToDoInstead() {
        val text = systemScreenProblem(SystemScreen.UsageAccess, "dev.questshelf")
        assertTrue(text, text.startsWith("The usage access screen could not be opened"))
        assertTrue(text, text.contains("optional"))
        assertTrue(text, text.endsWith("adb shell appops set dev.questshelf GET_USAGE_STATS allow"))
    }

    @Test
    fun theCommandNamesTheAppItRunsAs() {
        val text = systemScreenProblem(SystemScreen.UsageAccess, "dev.questshelf.debug")
        assertTrue(text, text.contains("appops set dev.questshelf.debug GET_USAGE_STATS"))
    }
}
