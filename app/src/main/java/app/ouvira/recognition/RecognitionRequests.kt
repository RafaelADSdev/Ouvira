package app.ouvira

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class RecognitionRequest { Microphone, LocalFile }

internal class RecognitionRequests {
    var pending by mutableStateOf<RecognitionRequest?>(null)
        private set
    private var microphoneExpired = false

    fun begin(request: RecognitionRequest): Boolean {
        if (pending != null) return false
        microphoneExpired = false
        pending = request
        return true
    }

    fun take(request: RecognitionRequest): Boolean {
        if (pending != request) return false
        pending = null
        return !microphoneExpired
    }

    fun stop() {
        // The file picker covers the activity by design. A microphone request expires here.
        if (pending == RecognitionRequest.Microphone) microphoneExpired = true
    }

    fun close() { pending = null }
}
