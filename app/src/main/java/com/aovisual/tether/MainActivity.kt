package com.aovisual.tether

import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.mtp.MtpObjectInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * AO Tether : branche le Sony A7 III en USB (mode MTP) et copie sur le téléphone
 * les RAW (.ARW) et JPEG qui n'ont pas encore été importés.
 *
 *  - JPEG  -> Pictures/AO_Tether   (visible dans la galerie)
 *  - RAW   -> Download/AO_Tether
 *
 * L'appli est protégée par le verrouillage d'écran du téléphone (code, schéma ou empreinte).
 */
class MainActivity : Activity() {

    companion object {
        const val SONY_VENDOR_ID = 0x054C
        const val ACTION_USB_PERMISSION = "com.aovisual.tether.USB_PERMISSION"
        const val REQ_UNLOCK = 1
        const val PREFS = "tether"
        const val KEY_DONE = "imported"
        const val RELOCK_AFTER_MS = 60_000L
        const val FOLDER = "AO_Tether"
    }

    private lateinit var usb: UsbManager
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var importBtn: Button
    private lateinit var resetBtn: Button

    private var unlocked = false
    private var authInProgress = false
    private var leftAt = 0L
    private var autoImportPending = false

    @Volatile
    private var busy = false

    // ---------------------------------------------------------------- cycle de vie

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()
        root.visibility = View.INVISIBLE

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
        autoImportPending = intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        if (authInProgress) return
        val expired = SystemClock.elapsedRealtime() - leftAt > RELOCK_AFTER_MS
        if (!unlocked || expired) askUnlock() else refreshUsb()
    }

    override fun onStop() {
        leftAt = SystemClock.elapsedRealtime()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) autoImportPending = true
        if (unlocked && !authInProgress) refreshUsb()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_UNLOCK) return
        authInProgress = false
        if (resultCode == RESULT_OK) {
            unlocked = true
            root.visibility = View.VISIBLE
            refreshUsb()
        } else {
            finish()
        }
    }

    // ---------------------------------------------------------------- verrouillage

    private fun askUnlock() {
        unlocked = false
        root.visibility = View.INVISIBLE
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val intent = if (km.isDeviceSecure) {
            km.createConfirmDeviceCredentialIntent("AO Tether", "Déverrouille pour accéder à tes photos")
        } else null
        if (intent == null) {
            // Pas de code d'écran : on refuse d'ouvrir l'appli.
            root.visibility = View.VISIBLE
            setStatus("Active d'abord un code, un schéma ou une empreinte dans les réglages du téléphone.")
            importBtn.isEnabled = false
            resetBtn.isEnabled = false
            return
        }
        authInProgress = true
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_UNLOCK)
    }

    // ---------------------------------------------------------------- USB

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = deviceFrom(intent)
                    if (granted && device != null && unlocked) {
                        runImport(device)
                    } else {
                        setStatus("Autorisation USB refusée.")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (unlocked) refreshUsb()
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (unlocked) refreshUsb()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceFrom(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun findCamera(): UsbDevice? =
        usb.deviceList.values.firstOrNull { it.vendorId == SONY_VENDOR_ID }

    private fun refreshUsb() {
        val camera = findCamera()
        if (camera == null) {
            setStatus("Branche l'A7 III avec le câble USB-C.\nRéglage boîtier : Connexion USB = MTP.")
            importBtn.isEnabled = false
            resetBtn.isEnabled = true
            autoImportPending = false
            return
        }
        setStatus("Boîtier détecté : ${camera.productName ?: "Sony"}")
        importBtn.isEnabled = !busy
        resetBtn.isEnabled = true
        if (autoImportPending) {
            autoImportPending = false
            startImport(camera)
        }
    }

    private fun startImport(camera: UsbDevice) {
        if (busy) return
        if (usb.hasPermission(camera)) {
            runImport(camera)
        } else {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags
            )
            usb.requestPermission(camera, pi)
        }
    }

    // ---------------------------------------------------------------- import

    private fun runImport(camera: UsbDevice) {
        if (busy) return
        busy = true
        ui { importBtn.isEnabled = false }
        Thread {
            try {
                doImport(camera)
            } catch (e: Exception) {
                log("Erreur : ${e.message}")
                setStatus("Import interrompu.")
            } finally {
                busy = false
                ui { importBtn.isEnabled = findCamera() != null }
            }
        }.start()
    }

    private fun doImport(camera: UsbDevice) {
        val conn = usb.openDevice(camera)
        if (conn == null) {
            setStatus("Impossible d'ouvrir le boîtier. Débranche et rebranche le câble.")
            return
        }
        val mtp = MtpDevice(camera)
        if (!mtp.open(conn)) {
            conn.close()
            setStatus("Le boîtier ne répond pas en MTP. Vérifie : Connexion USB = MTP.")
            return
        }
        try {
            setStatus("Lecture de la carte…")
            val storages = mtp.storageIds
            if (storages == null || storages.isEmpty()) {
                setStatus("Aucune carte trouvée dans le boîtier.")
                return
            }

            val done = prefs().getStringSet(KEY_DONE, emptySet())!!.toMutableSet()
            val todo = ArrayList<Pair<Int, MtpObjectInfo>>()
            for (storage in storages) {
                for ((handle, info) in listFiles(mtp, storage)) {
                    if (isPhoto(info.name) && key(info) !in done) todo.add(handle to info)
                }
            }
            if (todo.isEmpty()) {
                setStatus("Rien de nouveau : tout est déjà importé.")
                return
            }
            todo.sortBy { it.second.name }

            var ok = 0
            for ((i, item) in todo.withIndex()) {
                val (handle, info) = item
                setStatus("Copie ${i + 1}/${todo.size} : ${info.name}")
                if (copyOne(mtp, handle, info)) {
                    done.add(key(info))
                    prefs().edit().putStringSet(KEY_DONE, HashSet(done)).apply()
                    ok++
                } else {
                    log("Échec : ${info.name}")
                }
            }
            setStatus("Terminé : $ok/${todo.size} photos copiées.\nJPEG dans Images/$FOLDER, RAW dans Téléchargements/$FOLDER.")
            log("Import terminé : $ok/${todo.size}")
        } finally {
            mtp.close()
        }
    }

    /** Parcourt tous les dossiers de la carte et renvoie (handle, info) pour chaque fichier. */
    private fun listFiles(mtp: MtpDevice, storage: Int): List<Pair<Int, MtpObjectInfo>> {
        val files = ArrayList<Pair<Int, MtpObjectInfo>>()
        val seen = HashSet<Int>()
        val folders = ArrayDeque<Int>()

        // 0xFFFFFFFF (= -1) désigne la racine en MTP ; certains boîtiers préfèrent 0.
        var rootHandles = mtp.getObjectHandles(storage, 0, -1)
        if (rootHandles == null || rootHandles.isEmpty()) {
            rootHandles = mtp.getObjectHandles(storage, 0, 0)
        }
        rootHandles?.forEach { folders.add(it) }

        while (folders.isNotEmpty()) {
            val h = folders.removeFirst()
            if (!seen.add(h)) continue
            val info = mtp.getObjectInfo(h) ?: continue
            if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                mtp.getObjectHandles(storage, 0, h)?.forEach { folders.add(it) }
            } else {
                files.add(h to info)
            }
        }
        return files
    }

    private fun copyOne(mtp: MtpDevice, handle: Int, info: MtpObjectInfo): Boolean {
        val name = info.name
        val isJpeg = name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(
                MediaStore.MediaColumns.MIME_TYPE,
                if (isJpeg) "image/jpeg" else "application/octet-stream"
            )
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (isJpeg) "Pictures/" else "Download/") + FOLDER
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection: Uri =
            if (isJpeg) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val uri = contentResolver.insert(collection, values) ?: return false
        var success = false
        try {
            contentResolver.openFileDescriptor(uri, "w")?.use { pfd ->
                success = mtp.importFile(handle, pfd)
            }
        } catch (e: Exception) {
            success = false
        }
        if (success) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
        } else {
            contentResolver.delete(uri, null, null)
        }
        return success
    }

    private fun isPhoto(name: String?): Boolean {
        val n = name?.lowercase() ?: return false
        return n.endsWith(".arw") || n.endsWith(".jpg") || n.endsWith(".jpeg")
    }

    @Suppress("DEPRECATION")
    private fun key(info: MtpObjectInfo) =
        "${info.name}|${info.compressedSize}|${info.dateCreated}"

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- interface

    private fun buildUi() {
        val pad = dp(20)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "AO Tether"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
        })
        status = TextView(this).apply {
            textSize = 16f
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(status)

        importBtn = Button(this).apply {
            text = "Importer les nouvelles photos"
            isEnabled = false
            setOnClickListener { findCamera()?.let { startImport(it) } }
        }
        root.addView(importBtn)

        resetBtn = Button(this).apply {
            text = "Oublier l'historique (tout réimporter)"
            setOnClickListener {
                prefs().edit().remove(KEY_DONE).apply()
                log("Historique effacé : la prochaine fois, tout sera recopié.")
            }
        }
        root.addView(resetBtn)

        logView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(12), 0, 0)
        }
        logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        setContentView(root)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    private fun setStatus(text: String) = ui { status.text = text }

    private fun log(line: String) = ui {
        logView.append(line + "\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
