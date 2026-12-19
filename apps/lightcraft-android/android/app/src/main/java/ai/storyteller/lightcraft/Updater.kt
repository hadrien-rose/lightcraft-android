package ai.storyteller.lightcraft

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * (Hadrien) La mise à jour « en deux touchers », comme ses autres apps : au lancement (une fois par jour), `version.json`
 * de la dernière release de hadrien-rose/lightcraft-android ; une version plus récente → « Nouvelle version » ; « Mettre à
 * jour » → l'APK téléchargée, son SHA-256 et sa signature (celle de l'app installée) vérifiés, puis l'écran système
 * « Installer ». Le seul usage d'Internet de l'app : aucune photo ne sort.
 */
object Updater {
    private const val UPDATE_JSON = "https://github.com/hadrien-rose/lightcraft-android/releases/latest/download/version.json"
    private const val RELEASES = "https://github.com/hadrien-rose/lightcraft-android/releases/download/"
    private const val PREF = "hadrien-update"
    private const val DAY_MS = 24 * 3600 * 1000L
    private val main = Handler(Looper.getMainLooper())

    private fun installedCode(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    private fun installedName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    fun checkOnLaunch(act: Activity) {
        val p = act.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - p.getLong("checked", 0) < DAY_MS) return
        Thread {
            val latest = try { JSONObject(get(UPDATE_JSON)) } catch (_: Exception) { return@Thread }
            p.edit().putLong("checked", System.currentTimeMillis()).apply()
            if (latest.optLong("versionCode") <= installedCode(act)) return@Thread
            main.post { if (!act.isFinishing) offer(act, latest) }
        }.start()
    }

    private fun offer(act: Activity, latest: JSONObject) {
        val notes = latest.optString("notes").takeIf { it.isNotBlank() }?.let { it + "\n\n" } ?: ""
        AlertDialog.Builder(act).setTitle("Nouvelle version ${latest.optString("versionName")}")
            .setMessage(notes + "Installée : ${installedName(act)}")
            .setPositiveButton("Mettre à jour") { _, _ -> install(act, latest) }
            .setNegativeButton("Plus tard", null).show()
    }

    private fun install(act: Activity, latest: JSONObject) {
        if (!act.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(act).setTitle("Une autorisation d'abord")
                .setMessage("Android demande d'autoriser LightCraft à installer ses mises à jour (« Sources inconnues »). Active-la, puis relance LightCraft.")
                .setPositiveButton("Ouvrir le réglage") { _, _ -> act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}"))) }
                .setNegativeButton("Plus tard", null).show()
            act.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong("checked", 0).apply()
            return
        }
        val url = latest.optString("apk"); val sha = latest.optString("sha256").lowercase()
        if (!url.startsWith(RELEASES) || !url.endsWith(".apk") || ".." in url || sha.length != 64) return
        Toast.makeText(act, "Téléchargement de la mise à jour…", Toast.LENGTH_SHORT).show()
        val ctx = act.applicationContext
        Thread {
            try {
                val f = File(File(ctx.cacheDir, "update").apply { mkdirs() }, "lightcraft.apk")
                open(url).inputStream.use { i -> f.outputStream().use { i.copyTo(it) } }
                val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                check(got == sha) { "empreinte différente" }
                check(sameSigner(ctx, f)) { "signature différente de l'app installée" }
                commit(ctx, f)
                main.post { Toast.makeText(ctx, "Vérifiée. Confirme l'installation.", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                main.post { Toast.makeText(ctx, "Mise à jour impossible : ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun get(url: String): String = open(url).inputStream.bufferedReader().use { it.readText() }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(6) {
            val c = (URL(u).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 60_000
                setRequestProperty("User-Agent", "LightCraftHadrien")
            }
            val code = c.responseCode
            if (code in 300..399) { u = URL(URL(u), c.getHeaderField("Location")).toString(); require(u.startsWith("https://")); c.disconnect() }
            else { if (code != 200) throw IllegalStateException("HTTP $code"); return c }
        }
        throw IllegalStateException("trop de redirections")
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(ctx: Context, apk: File): Boolean {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val mine = pm.getPackageInfo(ctx.packageName, flags).signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
        val other = pm.getPackageArchiveInfo(apk.path, flags)?.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
        return mine.isNotEmpty() && mine == other
    }

    private fun commit(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("lightcraft.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(ctx, InstallReceiver::class.java).setAction("${ctx.packageName}.INSTALL")
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
    }
}

/** L'écran système « Installer » (Android le demande à la première mise à jour). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}
