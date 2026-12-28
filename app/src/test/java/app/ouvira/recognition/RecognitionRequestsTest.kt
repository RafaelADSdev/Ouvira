package app.ouvira

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecognitionRequestsTest {
    @Test fun unsolicitedOrDuplicatePermissionResultCannotStartListening() {
        val requests = RecognitionRequests()
        assertFalse(requests.take(RecognitionRequest.Microphone))
        assertTrue(requests.begin(RecognitionRequest.Microphone))
        assertTrue(requests.take(RecognitionRequest.Microphone))
        assertFalse(requests.take(RecognitionRequest.Microphone))
    }

    @Test fun stoppingDiscardsOutstandingPermissionButAllowsASeparateTapAfterResult() {
        val requests = RecognitionRequests()
        assertTrue(requests.begin(RecognitionRequest.Microphone))
        requests.stop()
        assertFalse(requests.begin(RecognitionRequest.Microphone))
        assertFalse(requests.take(RecognitionRequest.Microphone))
        assertTrue(requests.begin(RecognitionRequest.Microphone))
        assertTrue(requests.take(RecognitionRequest.Microphone))
    }

    @Test fun localPickerCanReturnAfterStopButLosesItsRequestOnClose() {
        val requests = RecognitionRequests()
        assertTrue(requests.begin(RecognitionRequest.LocalFile))
        requests.stop()
        assertFalse(requests.begin(RecognitionRequest.Microphone))
        assertFalse(requests.take(RecognitionRequest.Microphone))
        assertTrue(requests.take(RecognitionRequest.LocalFile))
        assertTrue(requests.begin(RecognitionRequest.LocalFile))
        requests.close()
        assertFalse(requests.take(RecognitionRequest.LocalFile))
    }
}
