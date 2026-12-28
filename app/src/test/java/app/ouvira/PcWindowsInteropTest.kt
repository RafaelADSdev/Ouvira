package app.ouvira

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=android.app.Application::class)
class PcWindowsInteropTest {
    @Test(timeout=45000) fun androidWebWindowsRoundTripKeepsOccurrencesAndText() {
        val runner = File("../clients/windows/Ouvira.Windows.Tests/bin/Release/net10.0/Ouvira.Windows.Tests.exe")
        assumeTrue("Build the Windows Release tests first", runner.isFile)
        val script = File("../clients/connect/test/selection-interop.mjs")
        assertTrue(script.isFile)
        val child = try {
            ProcessBuilder("node", script.absolutePath, runner.absolutePath)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        } catch (_: java.io.IOException) {
            assumeTrue("Node is required for three-client interoperability", false)
            return
        }
        try {
            val a = CollectionTrack("Céu de verão", "Lía", "Maré", 123456)
            val b = CollectionTrack("Amanhã", "João", "", 0)
            val selection = FriendsSelection("Seleção da manhã", listOf(a,b,a))
            child.outputStream.use { it.write(Base64.getEncoder().encode(selection.encode())) }
            assertTrue(child.waitFor(30,TimeUnit.SECONDS))
            assertEquals(0,child.exitValue())
            val bytes = Base64.getDecoder().decode(child.inputStream.readBytes())
            assertEquals(selection,readFriendsSelection(bytes.inputStream()))
        } finally { if (child.isAlive) child.destroyForcibly() }
    }

    @Test(timeout=60000) fun kotlinPlayerUsesRealWindowsServerAndExchangesSelection() {
        val runner = File("../clients/windows/Ouvira.Windows.Tests/bin/Release/net10.0/Ouvira.Windows.Tests.exe")
        assumeTrue("Build the Windows Release tests first", runner.isFile)
        val child = ProcessBuilder(runner.absolutePath,"--pc-interop").start()
        try {
            val reader = child.inputStream.bufferedReader()
            val (port, pin, code) = checkNotNull(reader.readLine()).trim().split(" ")
            val endpoint = PcEndpoint.loopbackForTest(port.toInt(),pin)
            val client = PcClient(endpoint)
            try {
                assertTrue(client.pair(code) in 1..3600L)
                val track = client.tracks().single()
                assertEquals("Brisa",track.title)
                assertEquals(512L,track.size)
                client.audio(track.id, 254L, 4L).use { audio ->
                    val bytes = ByteArray(4)
                    var position = 0
                    while (position < 4) {
                        val n = audio.read(bytes,position,4-position)
                        check(n>0)
                        position+=n
                    }
                    assertArrayEquals(byteArrayOf(-2,-1,0,1),bytes)
                }
            } finally { client.leave() }
            val a = CollectionTrack("Brisa","Lia","",123000)
            val b = CollectionTrack("Tarde","Lia","",234000)
            val selection = FriendsSelection("Seleção", listOf(a,b,a))
            child.outputStream.bufferedWriter().use { it.write(Base64.getEncoder().encodeToString(selection.encode())); it.newLine() }
            val restored = Base64.getDecoder().decode(checkNotNull(reader.readLine()))
            assertEquals(selection, readFriendsSelection(restored.inputStream()))
            assertTrue(child.waitFor(10,TimeUnit.SECONDS))
            assertEquals(0,child.exitValue())
        } finally { if (child.isAlive) child.destroyForcibly() }
    }
}
