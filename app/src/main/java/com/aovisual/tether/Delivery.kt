package com.aovisual.tether

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.DocumentsContract
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Réglages de la livraison client (mode : off, ftp, ftps, sftp, folder). */
class DeliveryConfig(
    var mode: String = "off",
    var host: String = "",
    var port: Int = 0,
    var user: String = "",
    var pass: String = "",
    var dir: String = "",
    var client: String = "",
    var maxPx: Int = 2000,
    var quality: Int = 85,
    var auto: Boolean = true,
    var treeUri: String = ""
)

/**
 * Livraison client : chaque photo reçue est convertie en JPEG redimensionné, mise dans une
 * file d'envoi (avec reprises) puis envoyée en FTP/FTPS/SFTP ou copiée dans un dossier cloud.
 */
object Delivery {
    private const val PREFS = "delivery"
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var appCtx: Context? = null
    private var started = false

    @Volatile var sent = 0
    @Volatile var lastError = ""
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile var logger: ((String) -> Unit)? = null

    fun load(ctx: Context): DeliveryConfig {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return DeliveryConfig(
            mode = p.getString("mode", "off") ?: "off",
            host = p.getString("host", "") ?: "",
            port = p.getInt("port", 0),
            user = p.getString("user", "") ?: "",
            pass = p.getString("pass", "") ?: "",
            dir = p.getString("dir", "") ?: "",
            client = p.getString("client", "") ?: "",
            maxPx = p.getInt("maxPx", 2000),
            quality = p.getInt("quality", 85),
            auto = p.getBoolean("auto", true),
            treeUri = p.getString("treeUri", "") ?: ""
        )
    }

    fun save(ctx: Context, c: DeliveryConfig) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("mode", c.mode).putString("host", c.host).putInt("port", c.port)
            .putString("user", c.user).putString("pass", c.pass).putString("dir", c.dir)
            .putString("client", c.client).putInt("maxPx", c.maxPx).putInt("quality", c.quality)
            .putBoolean("auto", c.auto).putString("treeUri", c.treeUri).apply()
    }

    private fun log(s: String) { logger?.invoke(s) }

    private fun outbox(ctx: Context) = File(ctx.filesDir, "outbox").apply { mkdirs() }

    fun pendingCount(ctx: Context): Int =
        outbox(ctx).listFiles()?.count { it.isFile && !it.name.startsWith(".") } ?: 0

    fun statusText(ctx: Context): String {
        val c = load(ctx)
        if (c.mode == "off") return "Envoi client : désactivé"
        val err = if (lastError.isNotEmpty()) " · en échec, nouvel essai automatique" else ""
        return "Envoi client : $sent envoyée(s) · ${pendingCount(ctx)} en attente$err"
    }

    @Synchronized
    private fun ensureStarted(ctx: Context) {
        appCtx = ctx.applicationContext
        if (started) return
        started = true
        exec.scheduleWithFixedDelay({ flush() }, 15, 15, TimeUnit.SECONDS)
    }

    /** Prépare le JPEG de la photo et le met en file d'envoi (arrière-plan). */
    fun enqueue(ctx: Context, src: File) {
        val cfg = load(ctx)
        if (cfg.mode == "off") return
        ensureStarted(ctx)
        val app = ctx.applicationContext
        exec.execute {
            try {
                val base = src.name.substringBeforeLast('.')
                var out = File(outbox(app), "$base.jpg")
                if (out.exists()) out = File(outbox(app), "${System.currentTimeMillis()}_$base.jpg")
                val tmp = File(outbox(app), ".tmp_${out.name}")
                if (makeJpeg(src, cfg.maxPx, cfg.quality, tmp)) {
                    tmp.renameTo(out)
                } else {
                    tmp.delete()
                    log("Livraison : JPEG impossible pour ${src.name}")
                }
            } catch (e: Exception) {
                log("Livraison : ${e.message}")
            }
            flush()
        }
    }

    @Synchronized
    private fun flush() {
        val ctx = appCtx ?: return
        val cfg = load(ctx)
        if (cfg.mode == "off") return
        val files = outbox(ctx).listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.sortedBy { it.lastModified() }
            ?: return
        for (f in files) {
            try {
                sendFile(ctx, cfg, f)
                f.delete()
                sent++
                lastError = ""
                log("Livraison : ${f.name} envoyée")
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                log("Livraison en échec (${f.name}) : $lastError")
                onChange?.invoke()
                return
            }
            onChange?.invoke()
        }
        onChange?.invoke()
    }

    /** Envoi d'un petit fichier de test pour vérifier les réglages. Retourne null si OK, sinon l'erreur. */
    fun test(ctx: Context, cfg: DeliveryConfig): String? {
        return try {
            val f = File(ctx.cacheDir, "ao-tether-test.txt")
            f.writeText("Test AO Tether " + java.util.Date())
            sendFile(ctx, cfg, f)
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    // ------------------------------------------------------------------ JPEG

    private fun makeJpeg(src: File, maxPx: Int, quality: Int, out: File): Boolean {
        val lower = src.name.lowercase()
        val isJpeg = lower.endsWith(".jpg") || lower.endsWith(".jpeg")
        var bmp: Bitmap? = null
        if (isJpeg) {
            bmp = decodeScaled(null, src, maxPx)
        } else {
            for (bytes in embeddedJpegs(src)) {
                bmp = decodeScaled(bytes, null, maxPx)
                if (bmp != null) break
            }
        }
        if (bmp == null) return false
        var result: Bitmap = bmp
        val deg = try {
            when (ExifInterface(src.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) { 0 }
        if (deg != 0) {
            result = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        }
        FileOutputStream(out).use { result.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        return true
    }

    private fun decodeScaled(bytes: ByteArray?, file: File?, maxPx: Int): Bitmap? {
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            else BitmapFactory.decodeFile(file!!.absolutePath, o)
            if (o.outWidth <= 0) return null
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= maxPx) sample *= 2
            val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
            val b = (if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
            else BitmapFactory.decodeFile(file!!.absolutePath, o2)) ?: return null
            val m = maxOf(b.width, b.height)
            if (m > maxPx) {
                val r = maxPx.toFloat() / m
                Bitmap.createScaledBitmap(b, (b.width * r).toInt(), (b.height * r).toInt(), true)
            } else b
        } catch (_: Throwable) {
            null
        }
    }

    /** Aperçus JPEG intégrés dans un RAW (du plus grand au plus petit). */
    private fun embeddedJpegs(f: File): List<ByteArray> {
        val d = f.readBytes()
        val starts = ArrayList<Int>()
        var i = 0
        while (i < d.size - 3) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()) starts.add(i)
            i++
        }
        val parts = ArrayList<ByteArray>()
        for ((n, s) in starts.withIndex()) {
            val limit = if (n + 1 < starts.size) starts[n + 1] else d.size
            var e = limit
            var j = limit - 2
            while (j > s + 2) {
                if (d[j] == 0xFF.toByte() && d[j + 1] == 0xD9.toByte()) { e = j + 2; break }
                j--
            }
            if (e - s > 20_000) parts.add(d.copyOfRange(s, e))
        }
        return parts.sortedByDescending { it.size }
    }

    // ------------------------------------------------------------------ envoi

    private fun clean(s: String) = s.trim().trim('/').replace("\\", "/")

    private fun remoteDir(cfg: DeliveryConfig): String =
        listOf(clean(cfg.dir), clean(cfg.client)).filter { it.isNotEmpty() }.joinToString("/")

    private fun sendFile(ctx: Context, cfg: DeliveryConfig, f: File) {
        when (cfg.mode) {
            "ftp", "ftps" -> sendFtp(cfg, f)
            "sftp" -> sendSftp(cfg, f)
            "folder" -> sendFolder(ctx, cfg, f)
            else -> throw IllegalStateException("Livraison désactivée")
        }
    }

    private fun sendFtp(cfg: DeliveryConfig, f: File) {
        if (cfg.host.isBlank()) throw IllegalStateException("Adresse du serveur manquante")
        val tls = cfg.mode == "ftps"
        val c: FTPClient = if (tls) FTPSClient() else FTPClient()
        c.connectTimeout = 15000
        c.defaultTimeout = 30000
        try {
            c.connect(cfg.host.trim(), if (cfg.port > 0) cfg.port else 21)
            if (!c.login(cfg.user, cfg.pass)) throw IllegalStateException("Identifiant ou mot de passe refusé")
            if (tls) {
                (c as FTPSClient).execPBSZ(0)
                c.execPROT("P")
            }
            c.enterLocalPassiveMode()
            c.setFileType(FTP.BINARY_FILE_TYPE)
            val dir = remoteDir(cfg)
            if (dir.isNotEmpty()) {
                if (dir.startsWith("/")) c.changeWorkingDirectory("/")
                for (seg in dir.split("/").filter { it.isNotEmpty() }) {
                    if (!c.changeWorkingDirectory(seg)) {
                        c.makeDirectory(seg)
                        if (!c.changeWorkingDirectory(seg)) throw IllegalStateException("Dossier distant inaccessible : $seg")
                    }
                }
            }
            FileInputStream(f).use { ins ->
                if (!c.storeFile(f.name, ins)) throw IllegalStateException("Envoi refusé : ${c.replyString.trim()}")
            }
        } finally {
            try { if (c.isConnected) { c.logout(); c.disconnect() } } catch (_: Exception) {}
        }
    }

    private fun sendSftp(cfg: DeliveryConfig, f: File) {
        if (cfg.host.isBlank()) throw IllegalStateException("Adresse du serveur manquante")
        val jsch = JSch()
        val session = jsch.getSession(cfg.user, cfg.host.trim(), if (cfg.port > 0) cfg.port else 22)
        session.setPassword(cfg.pass)
        session.setConfig("StrictHostKeyChecking", "no")
        session.connect(15000)
        try {
            val ch = session.openChannel("sftp") as ChannelSftp
            ch.connect(15000)
            try {
                val dir = remoteDir(cfg)
                if (dir.isNotEmpty()) {
                    if (dir.startsWith("/")) ch.cd("/")
                    for (seg in dir.split("/").filter { it.isNotEmpty() }) {
                        try { ch.cd(seg) } catch (_: Exception) {
                            ch.mkdir(seg)
                            ch.cd(seg)
                        }
                    }
                }
                FileInputStream(f).use { ch.put(it, f.name) }
            } finally {
                ch.disconnect()
            }
        } finally {
            session.disconnect()
        }
    }

    // Dossier cloud choisi avec le sélecteur Android (Drive, MEGA, Dropbox…).
    private fun findChild(ctx: Context, tree: Uri, parentId: String, name: String): String? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        ctx.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return c.getString(0)
        }
        return null
    }

    private fun sendFolder(ctx: Context, cfg: DeliveryConfig, f: File) {
        if (cfg.treeUri.isBlank()) throw IllegalStateException("Aucun dossier choisi")
        val tree = Uri.parse(cfg.treeUri)
        var parentId = DocumentsContract.getTreeDocumentId(tree)
        val sub = clean(cfg.client)
        if (sub.isNotEmpty()) {
            parentId = findChild(ctx, tree, parentId, sub) ?: run {
                val created = DocumentsContract.createDocument(
                    ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, parentId),
                    DocumentsContract.Document.MIME_TYPE_DIR, sub
                ) ?: throw IllegalStateException("Création du dossier client impossible")
                DocumentsContract.getDocumentId(created)
            }
        }
        if (findChild(ctx, tree, parentId, f.name) != null) return // déjà envoyée
        val mime = if (f.name.endsWith(".txt")) "text/plain" else "image/jpeg"
        val uri = DocumentsContract.createDocument(
            ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, parentId), mime, f.name
        ) ?: throw IllegalStateException("Création du fichier impossible dans ce dossier")
        ctx.contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(f).use { it.copyTo(out) } }
            ?: throw IllegalStateException("Écriture impossible dans ce dossier")
    }
}
