// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.sync

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import helium314.keyboard.dictionarypack.DictionaryPackConstants
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.emoji.SupportedEmojis
import helium314.keyboard.latin.AppUpgrade
import helium314.keyboard.latin.database.ClipboardDao
import helium314.keyboard.latin.database.Database
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.DeviceProtectedUtils
import helium314.keyboard.latin.utils.LayoutUtilsCustom
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.getActivity
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.protectedPrefs
import helium314.keyboard.settings.SettingsActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class SyncPayload(
    val v: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val device: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    val clipboard: List<SyncClipEntry> = emptyList(),
    val settings: Map<String, String> = emptyMap(),
    val protectedSettings: Map<String, String> = emptyMap()
)

@Serializable
data class SyncClipEntry(
    val timestamp: Long,
    val pinned: Boolean,
    val text: String,
    val triggerKey: String = ""
)

object SyncSerializer {
    private const val PREFS_FILE_NAME = "preferences.json"
    private const val PROTECTED_PREFS_FILE_NAME = "protected_preferences.json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // Credentials & device-local sync state that must stay on-device and never be overwritten by restore
    private val EXCLUDED_SETTING_KEYS = setOf(
        "sync_encrypted_code",
        "sync_code_iv",
        "sync_auth_token",
        "sync_account_email",
        "sync_password_hash",
        "sync_last_synced",
        "sync_clipboard_enabled",
        "ai_api_key",
    )

    private val backupFilePatterns by lazy {
        listOf(
            "blacklists${File.separator}.*\\.txt".toRegex(),
            "layouts${File.separator}.*${LayoutUtilsCustom.CUSTOM_LAYOUT_PREFIX}+\\..{0,4}".toRegex(),
            "dicts${File.separator}.*${File.separator}.*user\\.dict".toRegex(),
            "UserHistoryDictionary.*${File.separator}UserHistoryDictionary.*\\.(body|header)".toRegex(),
            "custom_background_image.*".toRegex(),
            "custom_font".toRegex(),
            "custom_emoji_font".toRegex(),
        )
    }

    /**
     * Serializes all app settings, protected settings, custom files (layouts, dictionaries,
     * blacklists, user history, custom background/fonts), and database (clipboard) into the
     * exact same ZIP format as Settings -> Advanced -> Backup & Restore.
     */
    fun serialize(context: Context, syncClipboard: Boolean = true): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zipStream ->
            val filesDir = context.filesDir
            if (filesDir != null) {
                val filesPath = filesDir.path + File.separator
                filesDir.walk().forEach { file ->
                    val path = file.path.replace(filesPath, "")
                    if (file.isFile && backupFilePatterns.any { path.matches(it) }) {
                        zipStream.putNextEntry(ZipEntry(path))
                        FileInputStream(file).buffered().use { it.copyTo(zipStream, 1024) }
                        zipStream.closeEntry()
                    }
                }
            }

            val protectedFilesDir = DeviceProtectedUtils.getFilesDir(context)
            val protectedFilesPath = protectedFilesDir.path + File.separator
            protectedFilesDir.walk().forEach { file ->
                val path = file.path.replace(protectedFilesPath, "")
                if (file.isFile && backupFilePatterns.any { path.matches(it) }) {
                    zipStream.putNextEntry(ZipEntry(file.path.replace(protectedFilesDir.path, "unprotected")))
                    FileInputStream(file).buffered().use { it.copyTo(zipStream, 1024) }
                    zipStream.closeEntry()
                }
            }

            if (syncClipboard) {
                val dbFile = context.getDatabasePath(Database.NAME)
                if (dbFile.exists()) {
                    zipStream.putNextEntry(ZipEntry(Database.NAME))
                    FileInputStream(dbFile).buffered().use { it.copyTo(zipStream, 1024) }
                    zipStream.closeEntry()
                }
            }

            val prefsFiltered = context.prefs().all.filterKeys { !EXCLUDED_SETTING_KEYS.contains(it) }
            zipStream.putNextEntry(ZipEntry(PREFS_FILE_NAME))
            settingsToJsonStream(prefsFiltered, zipStream)
            zipStream.closeEntry()

            val protectedFiltered = context.protectedPrefs().all.filterKeys { !EXCLUDED_SETTING_KEYS.contains(it) }
            zipStream.putNextEntry(ZipEntry(PROTECTED_PREFS_FILE_NAME))
            settingsToJsonStream(protectedFiltered, zipStream)
            zipStream.closeEntry()
        }
        return bos.toByteArray()
    }

    /**
     * Restores the backup on the IO thread. Caller must invoke [applyRestoredStateOnMainThread]
     * on Dispatchers.Main afterwards so Settings, Subtypes, Layouts, and Theme reload properly.
     */
    fun deserialize(context: Context, data: ByteArray) {
        // Check for ZIP magic bytes ('P', 'K')
        if (data.size >= 2 && data[0] == 0x50.toByte() && data[1] == 0x4B.toByte()) {
            deserializeZip(context, data)
        } else {
            deserializeLegacyGzip(context, data)
        }
    }

    fun applyRestoredStateOnMainThread(context: Context) {
        AppUpgrade.checkVersionUpgrade(context)
        AppUpgrade.transferOldPinnedClips(context)
        Settings.getInstance().startListener()
        SubtypeSettings.reloadEnabledSubtypes(context)
        val newDictBroadcast = Intent(DictionaryPackConstants.NEW_DICTIONARY_INTENT_ACTION)
        context.sendBroadcast(newDictBroadcast)
        LayoutUtilsCustom.onLayoutFileChanged()
        LayoutUtilsCustom.removeMissingLayouts(context)
        (context.getActivity() as? SettingsActivity)?.prefChanged()
        SupportedEmojis.load(context)
        KeyboardSwitcher.getInstance().setThemeNeedsReload()
    }

    private fun deserializeZip(context: Context, zipBytes: ByteArray) {
        val filesDir = context.filesDir ?: return
        val deviceProtectedFilesDir = DeviceProtectedUtils.getFilesDir(context)
        val restoredDb = context.getDatabasePath(Database.NAME + "_restored")

        // Preserve local sync session & API key so restoring doesn't sign the user out
        val protectedPrefs = context.protectedPrefs()
        val preservedProtected = EXCLUDED_SETTING_KEYS.mapNotNull { key ->
            protectedPrefs.all[key]?.let { key to it }
        }.toMap()
        val prefs = context.prefs()
        val preservedPrefs = EXCLUDED_SETTING_KEYS.mapNotNull { key ->
            prefs.all[key]?.let { key to it }
        }.toMap()

        filesDir.deleteRecursively()
        deviceProtectedFilesDir.deleteRecursively()
        LayoutUtilsCustom.onLayoutFileChanged()
        Settings.getInstance().stopListener()

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val entryName = entry.name
                if (entryName.startsWith("unprotected${File.separator}") || entryName.startsWith("unprotected/")) {
                    val adjustedName = entryName
                        .removePrefix("unprotected${File.separator}")
                        .removePrefix("unprotected/")
                        .replace('/', File.separatorChar)
                    if (backupFilePatterns.any { adjustedName.matches(it) }) {
                        val file = File(deviceProtectedFilesDir, adjustedName)
                        copyStreamToNewFile(zip, file)
                    }
                } else {
                    val normalizedName = entryName.replace('/', File.separatorChar)
                    if (backupFilePatterns.any { normalizedName.matches(it) }) {
                        val file = File(filesDir, normalizedName)
                        copyStreamToNewFile(zip, file)
                    } else if (entryName == Database.NAME) {
                        copyStreamToNewFile(zip, restoredDb)
                    } else if (entryName == PREFS_FILE_NAME) {
                        val prefLines = String(zip.readBytes(), Charsets.UTF_8).split("\n")
                        prefs.edit { clear() }
                        readJsonLinesToSettings(prefLines, prefs)
                        restorePreservedValues(prefs, preservedPrefs)
                    } else if (entryName == PROTECTED_PREFS_FILE_NAME) {
                        val prefLines = String(zip.readBytes(), Charsets.UTF_8).split("\n")
                        protectedPrefs.edit { clear() }
                        readJsonLinesToSettings(prefLines, protectedPrefs)
                        restorePreservedValues(protectedPrefs, preservedProtected)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        Database.copyFromDb(restoredDb, context)
    }

    private fun copyStreamToNewFile(input: ZipInputStream, file: File) {
        file.parentFile?.mkdirs()
        file.outputStream().use { out ->
            input.copyTo(out)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun restorePreservedValues(prefs: SharedPreferences, preserved: Map<String, Any>) {
        if (preserved.isEmpty()) return
        prefs.edit {
            preserved.forEach { (key, value) ->
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun settingsToJsonStream(settings: Map<String?, Any?>, out: OutputStream) {
        val booleans = settings.filter { it.key is String && it.value is Boolean } as Map<String, Boolean>
        val ints = settings.filter { it.key is String && it.value is Int } as Map<String, Int>
        val longs = settings.filter { it.key is String && it.value is Long } as Map<String, Long>
        val floats = settings.filter { it.key is String && it.value is Float } as Map<String, Float>
        val strings = settings.filter { it.key is String && it.value is String } as Map<String, String>
        val stringSets = settings.filter { it.key is String && it.value is Set<*> } as Map<String, Set<String>>
        out.write("boolean settings\n".toByteArray())
        out.write(Json.encodeToString(booleans).toByteArray())
        out.write("\nint settings\n".toByteArray())
        out.write(Json.encodeToString(ints).toByteArray())
        out.write("\nlong settings\n".toByteArray())
        out.write(Json.encodeToString(longs).toByteArray())
        out.write("\nfloat settings\n".toByteArray())
        out.write(Json.encodeToString(floats).toByteArray())
        out.write("\nstring settings\n".toByteArray())
        out.write(Json.encodeToString(strings).toByteArray())
        out.write("\nstring set settings\n".toByteArray())
        out.write(Json.encodeToString(stringSets).toByteArray())
    }

    private fun readJsonLinesToSettings(list: List<String>, prefs: SharedPreferences): Boolean {
        val i = list.iterator()
        val e = prefs.edit()
        try {
            while (i.hasNext()) {
                when (i.next()) {
                    "boolean settings" -> Json.decodeFromString<Map<String, Boolean>>(i.next()).forEach { e.putBoolean(it.key, it.value) }
                    "int settings" -> Json.decodeFromString<Map<String, Int>>(i.next()).forEach { e.putInt(it.key, it.value) }
                    "long settings" -> Json.decodeFromString<Map<String, Long>>(i.next()).forEach { e.putLong(it.key, it.value) }
                    "float settings" -> Json.decodeFromString<Map<String, Float>>(i.next()).forEach { e.putFloat(it.key, it.value) }
                    "string settings" -> Json.decodeFromString<Map<String, String>>(i.next()).forEach { e.putString(it.key, it.value) }
                    "string set settings" -> Json.decodeFromString<Map<String, Set<String>>>(i.next()).forEach { e.putStringSet(it.key, it.value) }
                }
            }
            e.apply()
            return true
        } catch (_: Exception) {
            return false
        }
    }

    private fun deserializeLegacyGzip(context: Context, gzippedData: ByteArray) {
        val decompressed = GZIPInputStream(ByteArrayInputStream(gzippedData)).readBytes()
        val payload = json.decodeFromString<SyncPayload>(String(decompressed, Charsets.UTF_8))

        Settings.getInstance().stopListener()

        if (payload.clipboard.isNotEmpty()) {
            val dao = ClipboardDao.getInstance(context)
            if (dao != null) {
                for (clip in payload.clipboard) {
                    dao.addClip(clip.timestamp, clip.pinned, clip.text, clip.triggerKey)
                }
            }
        }

        if (payload.settings.isNotEmpty()) {
            context.prefs().edit {
                payload.settings.forEach { (key, strVal) ->
                    if (!EXCLUDED_SETTING_KEYS.contains(key)) {
                        applyLegacySettingValue(this, key, strVal, context.prefs().all[key])
                    }
                }
            }
        }

        if (payload.protectedSettings.isNotEmpty()) {
            context.protectedPrefs().edit {
                payload.protectedSettings.forEach { (key, strVal) ->
                    if (!EXCLUDED_SETTING_KEYS.contains(key)) {
                        applyLegacySettingValue(this, key, strVal, context.protectedPrefs().all[key])
                    }
                }
            }
        }
    }

    private fun applyLegacySettingValue(editor: SharedPreferences.Editor, key: String, strVal: String, existingVal: Any?) {
        when (existingVal) {
            is Boolean -> editor.putBoolean(key, strVal.toBoolean())
            is Int -> editor.putInt(key, strVal.toIntOrNull() ?: 0)
            is Long -> editor.putLong(key, strVal.toLongOrNull() ?: 0L)
            is Float -> editor.putFloat(key, strVal.toFloatOrNull() ?: 0f)
            else -> {
                if (strVal == "true" || strVal == "false") {
                    editor.putBoolean(key, strVal.toBoolean())
                } else {
                    editor.putString(key, strVal)
                }
            }
        }
    }
}
