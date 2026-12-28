package app.ouvira.access

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import app.ouvira.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Rule as TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tela pública ligada ao Room e às preferências do app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class AccessLibraryTest {
    @get:TestRule val compose = createAndroidComposeRule<ComponentActivity>()
    @After fun close() { ApplicationProvider.getApplicationContext<Ouvira>().run { scope.cancel(); db.close() } }

    @Test fun realSourcesAndProfilesReachTheScreen() {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        app.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE).edit()
            .putString("profiles", """{"local":"Principal","bia":"Bia"}""").commit()
        runBlocking(Dispatchers.IO) { app.dao.save(Source("pasta", "Minhas músicas")) }
        compose.setContent { AccessScreen {} }
        compose.onNodeWithText("Bia").performScrollTo().performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("Minhas músicas").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Minhas músicas").performClick()
        compose.waitForIdle()
        Assert.assertEquals(AccessReason.SOURCE,
            AccessGate.check(app, AccessRequest("bia", AccessAction.LISTEN, source = "pasta", track = "x")).reason)
    }
}
