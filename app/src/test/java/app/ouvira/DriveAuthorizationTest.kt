package app.ouvira

import android.app.Activity
import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], application=android.app.Application::class)
class DriveAuthorizationTest {
    @Test fun googleErrorSurvivesCanceledResult() {
        val data=Intent().putExtra("test",10)
        val error=assertThrows(ApiException::class.java) {
            driveAuthorization(ActivityResult(Activity.RESULT_CANCELED,data)) {
                throw ApiException(Status(it.getIntExtra("test",0)))
            }
        }
        assertEquals(10,error.statusCode)
    }

    @Test fun missingDataDoesNotBlameUser() {
        val error=assertThrows(IOException::class.java) {
            driveAuthorization(ActivityResult(Activity.RESULT_CANCELED,null)) { fail() }
        }
        assertTrue(error.message!!.contains("sem detalhes"))
    }

    @Test fun launchFailureIsSeparate() {
        val data=Intent().putExtra(StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
            android.content.IntentSender.SendIntentException())
        val error=assertThrows(IOException::class.java) {
            driveAuthorization(ActivityResult(Activity.RESULT_CANCELED,data)) { fail() }
        }
        assertTrue(error.message!!.contains("abrir"))
    }

    @Test fun successfulResultIsParsed() {
        val data=Intent()
        assertSame(data,driveAuthorization(ActivityResult(Activity.RESULT_OK,data)) { it })
    }
}
