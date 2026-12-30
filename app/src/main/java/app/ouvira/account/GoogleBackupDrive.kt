package app.ouvira

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal const val BACKUP_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
internal data class BackupFile(val id: String, val created: Instant)
internal class GoogleBackupDrive(
    private val token: String,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }
) {
    private val fileName = "ouvira-profile-v1.gz"
    private val fileId = Regex("[a-zA-Z0-9_-]{1,200}")
    init { require(token.isNotBlank() && token.none { it.isWhitespace() || it.isISOControl() }) }

    private fun request(path: String, limit: Int = 64 * 1024, body: ByteArray? = null,
                        type: String = ""): ByteArray {
        val connection = open(URL("https://www.googleapis.com/$path"))
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", type)
                connection.outputStream.use { it.write(body) }
            }
            when (connection.responseCode) {
                200, 201 -> Unit
                401, 403 -> throw LibraryBackupException("O Google não autorizou o backup. Confira a conta e a permissão do Ouvira.")
                else -> throw LibraryBackupException("O Google Drive não concluiu a operação. Confira a conexão e o espaço disponível.")
            }
            return connection.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(count > 0 && output.size() + count <= limit)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        } finally { connection.disconnect() }
    }

    fun account(): String = JSONObject(request("drive/v3/about?fields=user(emailAddress)").decodeToString())
        .getJSONObject("user").getString("emailAddress").also { require(validAccountEmail(it)) }

    fun list(): List<BackupFile> {
        val query = "drive/v3/files?spaces=appDataFolder&q=name%3D%27$fileName%27%20and%20trashed%3Dfalse" +
            "&orderBy=createdTime%20desc&pageSize=25&fields=files(id,createdTime)"
        val files = JSONObject(request(query).decodeToString()).getJSONArray("files")
        return List(files.length()) { i ->
            val file = files.getJSONObject(i)
            BackupFile(file.getString("id").also { require(fileId.matches(it)) },
                Instant.parse(file.getString("createdTime")))
        }
    }

    fun download(file: BackupFile): ProfileBackup {
        require(fileId.matches(file.id))
        return ProfileBackup.decode(request("drive/v3/files/${file.id}?alt=media", DRIVE_BACKUP_LIMIT))
    }

    fun upload(bytes: ByteArray) {
        require(bytes.size in 1..DRIVE_BACKUP_LIMIT)
        val boundary = "ouvira-${UUID.randomUUID()}"
        val metadata = """{"name":"$fileName","parents":["appDataFolder"]}"""
        val content = ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" +
            "$metadata\r\n--$boundary\r\nContent-Type: application/gzip\r\n\r\n").encodeToByteArray() +
            bytes + "\r\n--$boundary--\r\n".encodeToByteArray()
        val reply = request("upload/drive/v3/files?uploadType=multipart&fields=id,size",
            body = content, type = "multipart/related; boundary=$boundary")
        val file = JSONObject(reply.decodeToString())
        require(fileId.matches(file.getString("id")) && file.getLong("size") == bytes.size.toLong())
    }
}
