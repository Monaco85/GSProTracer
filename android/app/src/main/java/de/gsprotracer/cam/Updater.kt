package de.gsprotracer.cam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Updates für die Connector-Kamera aus einem eigenen GitHub-Release.
 */
class Updater(private val context: Context) {

    data class Release(val build: Long, val name: String, val apiUrl: String, val sizeBytes: Long)

    private val prefs = context.getSharedPreferences("camera_update", Context.MODE_PRIVATE)

    var token: String
        get() = runCatching {
            val saved = prefs.getString("encrypted_token", null) ?: return ""
            val bytes = Base64.decode(saved, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, tokenKey(), GCMParameterSpec(128, bytes, 0, 12))
            cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
        }.getOrDefault("")
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                prefs.edit().remove("encrypted_token").apply()
                return
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, tokenKey())
            val encrypted = cipher.iv + cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            prefs.edit().putString("encrypted_token", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
        }

    private fun tokenKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    fun installedBuild(): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    fun installedName(): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    /** Neuester veroeffentlichter Build. Wirft eine Exception mit lesbarer Meldung. */
    fun latest(): Release {
        val c = open(RELEASE_URL, "application/vnd.github+json", token)
        try {
            when (val code = c.responseCode) {
                200 -> Unit
                401, 403 -> throw IllegalStateException("Token ungültig oder GitHub-Limit erreicht (HTTP $code)")
                404 -> throw IllegalStateException("Noch kein Build veröffentlicht (oder Repo privat und kein Token)")
                else -> throw IllegalStateException("GitHub antwortet mit HTTP $code")
            }
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val assets = json.getJSONArray("assets")
            var newest: Release? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.getString("name")
                val build = ASSET_NAME.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                val size = a.optLong("size")
                val id = a.optLong("id")
                if (id > 0 && size in 1..MAX_APK_BYTES && build > (newest?.build ?: 0)) {
                    newest = Release(build, name, "$REPO_API/releases/assets/$id", size)
                }
            }
            return newest ?: error("Im Release liegt keine passende Connector-APK")
        } finally {
            c.disconnect()
        }
    }

    /** Laedt die APK in den Cache. GitHub leitet auf einen signierten Speicher-Link um; dorthin darf der Token nicht mit. */
    fun download(r: Release, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").also { it.mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, r.name)

        var auth = token
        var url = if (auth.isEmpty()) "$PUBLIC_RELEASE/${r.name}" else r.apiUrl
        for (hop in 0 until 6) {
            val c = open(url, "application/octet-stream", auth)
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    url = c.getHeaderField("Location") ?: throw IllegalStateException("Umleitung ohne Ziel")
                    auth = ""
                    continue
                }
                if (code != 200) throw IllegalStateException("Download fehlgeschlagen (HTTP $code)")
                c.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            done += n
                            check(done <= r.sizeBytes) { "Die APK ist größer als im Release angegeben." }
                            out.write(buf, 0, n)
                            val pct = (done * 100 / r.sizeBytes).toInt()
                            if (pct != last) { last = pct; onProgress(pct) }
                        }
                        check(done == r.sizeBytes) { "Der Download ist unvollständig." }
                    }
                }
                verifyPackage(file, r.build)
                return file
            } catch (error: Exception) {
                file.delete()
                throw error
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("Zu viele Umleitungen")
    }

    private fun verifyPackage(file: File, build: Long) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: error("Ungültige APK.")
        val installed = pm.getPackageInfo(context.packageName, flags)
        check(candidate.packageName == installed.packageName && candidate.longVersionCode == build &&
            build > installed.longVersionCode) { "Die APK gehört nicht zu diesem Update." }
        val installedSigners = installed.signingInfo?.apkContentsSigners ?: error("Unbekannte App-Signatur.")
        val apkSigners = candidate.signingInfo?.apkContentsSigners ?: error("Die APK ist unsigniert.")
        check(apkSigners.toSet() == installedSigners.toSet()) { "Die APK hat einen anderen Signaturschlüssel." }
    }

    /** Startet den Android-Installer. false = zuerst Erlaubnis "Unbekannte Apps installieren" noetig. */
    fun install(activity: Activity, file: File): Boolean {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            return false
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return true
    }

    private fun open(url: String, accept: String, auth: String): HttpURLConnection {
        val target = URL(url)
        check(target.protocol == "https") { "GitHub-Updates erfordern HTTPS." }
        val c = target.openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("User-Agent", "GolfConnectorCamera")
        if (auth.isNotEmpty() && target.host == "api.github.com") {
            c.setRequestProperty("Authorization", "Bearer $auth")
        }
        return c
    }

    companion object {
        private const val REPO_API = "https://api.github.com/repos/Monaco85/GSProTracer"
        private const val RELEASE_URL = "$REPO_API/releases/tags/connector-cam-latest"
        private const val PUBLIC_RELEASE = "https://github.com/Monaco85/GSProTracer/releases/download/connector-cam-latest"
        private const val KEY_ALIAS = "connector-camera-update-token"
        private const val MAX_APK_BYTES = 64L * 1024 * 1024
        private val ASSET_NAME = Regex("golf-connector-kamera-v([0-9]+)\\.apk")
    }
}
