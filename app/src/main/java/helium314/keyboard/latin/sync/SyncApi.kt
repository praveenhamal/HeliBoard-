// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

@Serializable
data class AuthRequest(
    val email: String,
    val passwordHash: String
)

@Serializable
data class AuthResponse(
    val success: Boolean = false,
    val email: String = "",
    val token: String = "",
    val error: String? = null
)

@Serializable
data class CloudBackupInfo(
    val id: String,
    val createdAt: Long,
    val size: Long = 0
)

@Serializable
data class BackupListResponse(
    val success: Boolean = false,
    val backups: List<CloudBackupInfo> = emptyList(),
    val error: String? = null
)

object SyncApi {
    private val json = Json { ignoreUnknownKeys = true }

    fun register(endpoint: String, email: String, passwordHash: String): Result<AuthResponse> {
        return postAuth(normalizeEndpoint(endpoint) + "/auth/register", email, passwordHash)
    }

    fun login(endpoint: String, email: String, passwordHash: String): Result<AuthResponse> {
        return postAuth(normalizeEndpoint(endpoint) + "/auth/login", email, passwordHash)
    }

    private fun postAuth(urlString: String, email: String, passwordHash: String): Result<AuthResponse> {
        return runCatching {
            val url = URL(urlString)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 15_000
                readTimeout = 15_000
            }

            val body = json.encodeToString(AuthRequest(email, passwordHash))
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader()?.use { it.readText() }?.trim() ?: ""

            // Try to parse as JSON first regardless of status
            val parsed = runCatching { json.decodeFromString<AuthResponse>(respText) }.getOrNull()

            if (parsed != null) {
                if (code !in 200..299) throw IllegalStateException(parsed.error ?: "Error $code")
                return@runCatching parsed
            }

            // Not JSON — the Worker isn't running or Cloudflare is blocking it
            val preview = respText.take(120).replace("\n", " ")
            throw IllegalStateException(
                when {
                    code == 403 -> "Worker blocked (403). Go to Cloudflare → Worker → Settings and make sure 'workers.dev' route is enabled."
                    code == 404 -> "Worker not found (404). Make sure you deployed the latest index.js in Cloudflare dashboard."
                    code == 503 -> "Worker not deployed yet (503). Open Cloudflare dashboard and click Deploy."
                    respText.isBlank() -> "No response from worker (HTTP $code). Check Cloudflare dashboard."
                    else -> "HTTP $code — not JSON: $preview"
                }
            )
        }
    }

    fun putBlob(endpoint: String, token: String, encryptedBlob: ByteArray): Result<Long> {
        return runCatching {
            val url = URL(normalizeEndpoint(endpoint) + "/sync")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Content-Length", encryptedBlob.size.toString())
                connectTimeout = 20_000
                readTimeout = 20_000
            }

            conn.outputStream.use { it.write(encryptedBlob) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errorMsg = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $code"
                throw IllegalStateException("Upload failed: $errorMsg")
            }

            System.currentTimeMillis()
        }
    }

    fun listBackups(endpoint: String, token: String): Result<List<CloudBackupInfo>> {
        return runCatching {
            val url = URL(normalizeEndpoint(endpoint) + "/sync/list")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $token")
                connectTimeout = 15_000
                readTimeout = 15_000
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader()?.use { it.readText() }?.trim() ?: ""

            if (code !in 200..299) {
                val errResp = runCatching { json.decodeFromString<BackupListResponse>(respText) }.getOrNull()
                throw IllegalStateException(errResp?.error ?: "Failed to list backups (HTTP $code)")
            }

            val parsed = json.decodeFromString<BackupListResponse>(respText)
            parsed.backups
        }
    }

    fun getBlob(endpoint: String, token: String, backupId: String? = null): Result<ByteArray> {
        return runCatching {
            val query = if (!backupId.isNullOrBlank()) "?id=$backupId" else ""
            val url = URL(normalizeEndpoint(endpoint) + "/sync$query")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $token")
                connectTimeout = 15_000
                readTimeout = 15_000
            }

            val code = conn.responseCode
            if (code == 404) {
                throw NoSuchElementException("No cloud backup found for this account.")
            }
            if (code !in 200..299) {
                val errorMsg = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $code"
                throw IllegalStateException("Restore failed: $errorMsg")
            }

            conn.inputStream.use { it.readBytes() }
        }
    }

    fun deleteBlob(endpoint: String, token: String, backupId: String? = null): Result<Unit> {
        return runCatching {
            val query = if (!backupId.isNullOrBlank()) "?id=$backupId" else ""
            val url = URL(normalizeEndpoint(endpoint) + "/sync$query")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                setRequestProperty("Authorization", "Bearer $token")
                connectTimeout = 10_000
                readTimeout = 10_000
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errorMsg = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $code"
                throw IllegalStateException("Delete failed: $errorMsg")
            }
        }
    }

    private fun normalizeEndpoint(endpoint: String): String {
        return endpoint.trim().removeSuffix("/")
    }
}
