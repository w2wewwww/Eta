package io.github.mangi.eta.config

import io.github.mangi.eta.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Debug must update the installed Eta package instead of creating a side-by-side .debug app. */
class AppPackageIdentityTest {
    @Test fun debugBuildKeepsInstalledEtaApplicationId() {
        assertEquals("io.github.mangi.eta", BuildConfig.APPLICATION_ID)
    }

    @Test fun upgradeVersionCodeIsNewerThanInstalledBuild() {
        assertTrue(BuildConfig.VERSION_CODE > 2026121601)
    }
}
