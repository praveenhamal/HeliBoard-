// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.sync

import android.content.Context
import androidx.core.content.edit
import helium314.keyboard.latin.utils.protectedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import javax.crypto.AEADBadTagException

sealed class SyncState {
    object SignedOut : SyncState()
    data class Ready(val email: String, val lastSyncedAt: Long) : SyncState()
}

class SyncRepository(private val context: Context) {
    companion object {
        const val DEFAULT_WORKER_ENDPOINT = "https://sleektype-sync.praveenhamal.workers.dev"

        const val PREF_SYNC_TOKEN = "sync_auth_token"
        const val PREF_SYNC_EMAIL = "sync_account_email"
        const val PREF_SYNC_PASSWORD_HASH = "sync_password_hash"
        const val PREF_SYNC_CLIPBOARD_ENABLED = "sync_clipboard_enabled"
        const val PREF_SYNC_LAST_SYNCED = "sync_last_synced"
    }

    private val prefs = context.protectedPrefs()

    fun getWorkerEndpoint(): String = DEFAULT_WORKER_ENDPOINT

    fun isClipboardSyncEnabled(): Boolean = prefs.getBoolean(PREF_SYNC_CLIPBOARD_ENABLED, true)

    fun setClipboardSyncEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(PREF_SYNC_CLIPBOARD_ENABLED, enabled) }
    }

    fun getLastSyncedAt(): Long = prefs.getLong(PREF_SYNC_LAST_SYNCED, 0L)

    fun setLastSyncedAt(ts: Long) {
        prefs.edit { putLong(PREF_SYNC_LAST_SYNCED, ts) }
    }

    fun getSavedEmail(): String? = prefs.getString(PREF_SYNC_EMAIL, null)

    fun getAuthToken(): String? = prefs.getString(PREF_SYNC_TOKEN, null)

    fun getCurrentState(): SyncState {
        val email = getSavedEmail()
        val token = getAuthToken()
        return if (!email.isNullOrBlank() && !token.isNullOrBlank()) {
            SyncState.Ready(email, getLastSyncedAt())
        } else {
            SyncState.SignedOut
        }
    }

    fun hashPassword(password: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    suspend fun register(email: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        val pwdHash = hashPassword(password)
        val result = SyncApi.register(getWorkerEndpoint(), email, pwdHash)
        result.map { resp ->
            prefs.edit {
                putString(PREF_SYNC_EMAIL, resp.email)
                putString(PREF_SYNC_TOKEN, resp.token)
                putString(PREF_SYNC_PASSWORD_HASH, pwdHash)
            }
        }
    }

    suspend fun login(email: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        val pwdHash = hashPassword(password)
        val result = SyncApi.login(getWorkerEndpoint(), email, pwdHash)
        result.map { resp ->
            prefs.edit {
                putString(PREF_SYNC_EMAIL, resp.email)
                putString(PREF_SYNC_TOKEN, resp.token)
                putString(PREF_SYNC_PASSWORD_HASH, pwdHash)
            }
        }
    }

    fun signOut() {
        prefs.edit {
            remove(PREF_SYNC_EMAIL)
            remove(PREF_SYNC_TOKEN)
            remove(PREF_SYNC_PASSWORD_HASH)
            remove(PREF_SYNC_LAST_SYNCED)
        }
    }

    suspend fun syncTo(): Result<Long> = withContext(Dispatchers.IO) {
        val token = getAuthToken() ?: return@withContext Result.failure(IllegalStateException("Not logged in."))
        val pwdHash = prefs.getString(PREF_SYNC_PASSWORD_HASH, "") ?: ""

        val plainBytes = SyncSerializer.serialize(context, syncClipboard = isClipboardSyncEnabled())
        val encryptedBlob = SyncCrypto.encrypt(pwdHash.take(16), plainBytes)

        val putResult = SyncApi.putBlob(getWorkerEndpoint(), token, encryptedBlob)
        putResult.onSuccess { updatedAt ->
            setLastSyncedAt(updatedAt)
        }
    }

    suspend fun listCloudBackups(): Result<List<CloudBackupInfo>> = withContext(Dispatchers.IO) {
        val token = getAuthToken() ?: return@withContext Result.failure(IllegalStateException("Not logged in."))
        SyncApi.listBackups(getWorkerEndpoint(), token)
    }

    suspend fun syncFrom(backupId: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val token = getAuthToken() ?: return@withContext Result.failure(IllegalStateException("Not logged in."))
        val pwdHash = prefs.getString(PREF_SYNC_PASSWORD_HASH, "") ?: ""

        val blobResult = SyncApi.getBlob(getWorkerEndpoint(), token, backupId)
        val blob = blobResult.getOrElse { return@withContext Result.failure(it) }

        val decryptedBytes = try {
            SyncCrypto.decrypt(pwdHash.take(16), blob)
        } catch (e: AEADBadTagException) {
            return@withContext Result.failure(IllegalStateException("Failed to decrypt cloud backup."))
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        try {
            SyncSerializer.deserialize(context, decryptedBytes)
            withContext(Dispatchers.Main) {
                SyncSerializer.applyRestoredStateOnMainThread(context)
            }
            setLastSyncedAt(System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteCloudBackup(backupId: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val token = getAuthToken() ?: return@withContext Result.failure(IllegalStateException("Not logged in."))
        SyncApi.deleteBlob(getWorkerEndpoint(), token, backupId)
    }
}
