package com.aovisual.tether

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mode Remote : le boîtier est en « PC Remote ». L'appli affiche le moniteur (live view),
 * les réglages, et garde les photos reçues dans une liste « En attente d'import ».
 * Rien n'arrive dans la galerie tant que tu n'as pas validé l'import.
 */
class RemoteActivity : Activity() {

    companion object {
        const val ACTION_PERM = "com.aovisual.tether.USB_PERMISSION_REMOTE"
        const val SONY_VENDOR_ID = 0x054C
        const val PREFS = "tether"
        const val KEY_HISTORY = "remote_history"
        const val FOLDER = "AO_Tether"
    }

    private enum class State(val color: Int) {
        IDLE(0xFF8A7F77.toInt()),
        READY(0xFF15CB98.toInt()),
        WORKING(0xFFE47F05.toInt()),
        ERROR(0xFFEF4444.toInt())
    }

    private val BG = 0xFF100B08.toInt()
    private val CARD = 0xFF1E1713.toInt()
    private val ACCENT = 0xFFE47F05.toInt()
    private val BROWN = 0xFF893300.toInt()
    private val TEAL = 0xFF15CB98.toInt()
    private val TEXT = 0xFFF8F4F0.toInt()
    private val MUTED = 0xFFA89C93.toInt()

    private lateinit var usb: UsbManager
    private lateinit var dot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var liveImg: ImageView
    private lateinit var infoMain: TextView
    private lateinit var infoSub: TextView
    private lateinit var pendingTitle: TextView
    private lateinit var pendingBox: LinearLayout
    private lateinit var pendingEmpty: TextView
    private lateinit var importSelBtn: Button
    private lateinit var importAllBtn: Button
    private lateinit var selectAllBtn: Button
    private lateinit var sendClientBtn: Button
    private lateinit var deliveryLabel: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var historyView: TextView
    private lateinit var logView: TextView

    private var lastState = State.IDLE
    private var lastTitle = "Boîtier non connecté"
    private var lastDetail = ""
    private var lastInfoMain = "f/—   —   ISO —   EV —"
    private var lastInfoSub = ""
    private var lastBmp: Bitmap? = null
    @Volatile
    private var fps = 0.0
    private var usbErrors = 0

    private val logLines = ArrayDeque<String>()
    private val selected = HashSet<String>()
    private val frameBusy = AtomicBoolean(false)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)

    @Volatile
    private var running = false
    private var worker: Thread? = null

    private val pendingDir: File by lazy { File(filesDir, "pending").apply { mkdirs() } }

    // ---------------------------------------------------------------- cycle de vie

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        setState(State.IDLE, "Boîtier non connecté", "")

        val filter = IntentFilter().apply {
            addAction(ACTION_PERM)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        if (!Lock.valid()) {
            finish()
            return
        }
        Lock.touch()
        refreshPending()
        refreshHistory()
        Delivery.logger = { log(it) }
        Delivery.onChange = { ui { updateDeliveryLabel() } }
        updateDeliveryLabel()
        connect()
    }

    override fun onStop() {
        Delivery.onChange = null
        running = false
        try {
            worker?.join(1500)
        } catch (_: InterruptedException) {
        }
        worker = null
        super.onStop()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERM -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = findCamera()
                    if (granted && device != null) startWorker(device)
                    else setState(State.ERROR, "Accès USB refusé", "Appuie sur Réessayer et accepte l'autorisation.")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    running = false
                    setState(State.IDLE, "Boîtier débranché", "Rebranche le câble USB-C.")
                }
            }
        }
    }

    // ---------------------------------------------------------------- connexion

    private fun findCamera(): UsbDevice? =
        usb.deviceList.values.firstOrNull { it.vendorId == SONY_VENDOR_ID }

    private fun connect() {
        if (running) return
        val cam = findCamera()
        if (cam == null) {
            setState(
                State.IDLE, "Boîtier non connecté",
                "Branche l'A7 III en USB-C.\nSur le boîtier : Configuration → Connexion USB → PC Remote."
            )
            return
        }
        if (usb.hasPermission(cam)) {
            startWorker(cam)
        } else {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this, 1, Intent(ACTION_PERM).setPackage(packageName), flags
            )
            setState(State.WORKING, "Autorisation USB", "Accepte la demande qui s'affiche.")
            usb.requestPermission(cam, pi)
        }
    }

    private fun startWorker(device: UsbDevice) {
        if (running) return
        running = true
        worker = Thread { runWorker(device) }.also { it.start() }
    }

    private fun runWorker(device: UsbDevice) {
        val ptp = PtpUsb(usb, device) { log(it) }
        val cam = SonyCamera(ptp) { log(it) }
        try {
            setState(State.WORKING, "Connexion au boîtier…", "")
            cam.connect()
            setState(
                State.READY, "Connecté : ${cam.model}",
                "Le moniteur démarre. Les photos prises arrivent dans la liste d'attente."
            )
            showInfo(cam)

            var lastProps = System.currentTimeMillis()
            var fpsStart = System.currentTimeMillis()
            var fpsCount = 0
            var liveFails = 0
            var liveOkOnce = false
            while (running) {
                val now = System.currentTimeMillis()
                if (now - lastProps > 1500) {
                    try {
                        cam.refreshProps()
                        lastProps = now
                        showInfo(cam)
                        receiveShots(cam)
                    } catch (e: PtpException) {
                        lastProps = now
                        log("USB (réglages) : ${e.message}")
                        ptp.recover()
                    }
                }

                var jpg: ByteArray? = null
                try {
                    jpg = cam.liveView()
                    usbErrors = 0
                } catch (e: PtpException) {
                    usbErrors++
                    log("USB : ${e.message} (${usbErrors}/6)")
                    if (usbErrors >= 6) throw e
                    ptp.recover()
                    Thread.sleep(300)
                    continue
                }
                if (jpg != null) {
                    if (!liveOkOnce) {
                        liveOkOnce = true
                        log("Live view : première image reçue (${jpg.size / 1024} Ko)")
                    }
                    liveFails = 0
                    showFrame(jpg)
                    fpsCount++
                    val t = System.currentTimeMillis()
                    if (t - fpsStart >= 2000) {
                        fps = fpsCount * 1000.0 / (t - fpsStart)
                        fpsCount = 0
                        fpsStart = t
                    }
                } else {
                    liveFails++
                    if (liveFails == 30 || liveFails % 200 == 0) {
                        log("Live view indisponible (code 0x${Integer.toHexString(cam.lastLiveCode)}), nouvel essai…")
                    }
                    if (liveFails == 60) {
                        setState(
                            State.READY, "Connecté : ${cam.model}",
                            "Pas d'image en direct pour l'instant. Reste en mode photo (pas en lecture ni dans les menus)."
                        )
                    }
                    // Une image « pas prête » est normale : on réessaie tout de suite.
                    Thread.sleep(if (liveFails < 30) 8L else 300L)
                }
            }
        } catch (e: NotRemoteModeException) {
            log("Le boîtier n'expose pas les commandes PC Remote")
            setState(
                State.ERROR, "Boîtier pas en mode PC Remote",
                "Sur le boîtier : Configuration → Connexion USB → PC Remote. Puis débranche, rebranche et relance."
            )
        } catch (e: Exception) {
            log("Erreur : ${e.message ?: e.javaClass.simpleName}")
            setState(State.ERROR, "Connexion interrompue", e.message ?: "Erreur inconnue")
        } finally {
            ptp.close()
            running = false
        }
    }

    // ---------------------------------------------------------------- photos reçues

    private fun receiveShots(cam: SonyCamera) {
        var guard = 0
        while (running && cam.shotWaiting() && guard < 30) {
            guard++
            setState(State.WORKING, "Réception d'une photo…", "")
            val f = cam.fetchShot(pendingDir)
            if (f != null) {
                log("Photo en attente : ${f.name}")
                ui { refreshPending() }
                if (Delivery.load(this).auto) Delivery.enqueue(this, f)
            }
            cam.refreshProps()
            if (f == null) break
        }
        if (guard > 0) setState(State.READY, "Connecté : ${cam.model}", "Photo reçue : elle est dans la liste d'attente.")
    }

    // ---------------------------------------------------------------- affichage live

    private fun showFrame(jpg: ByteArray) {
        if (!frameBusy.compareAndSet(false, true)) return
        val bmp: Bitmap? = try {
            BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
        } catch (_: Exception) {
            null
        }
        ui {
            if (bmp != null) {
                lastBmp = bmp
                liveImg.setImageBitmap(bmp)
            }
            frameBusy.set(false)
        }
    }

    private fun showInfo(cam: SonyCamera) {
        val f = cam.prop(0x5007)
        val s = cam.prop(0xD20D)
        val iso = cam.prop(0xD21E)
        val ev = cam.prop(0x5010)
        val main = listOf(fmtF(f), fmtShutter(s), fmtIso(iso), fmtEv(ev)).joinToString("   ")
        val bat = cam.prop(0xD218)
        val mem = cam.prop(0xD215)
        val lv = cam.prop(0xD221)
        val sub = "Batterie : ${bat ?: "—"}   ·   Mémoire : ${mem?.let { "0x" + java.lang.Long.toHexString(it) } ?: "—"}" +
            "   ·   Live : ${lv ?: "—"}" +
            (if (fps > 0) "   ·   " + String.format(Locale.US, "%.1f", fps) + " i/s" else "")
        ui {
            lastInfoMain = main
            lastInfoSub = sub
            infoMain.text = main
            infoSub.text = sub
        }
    }

    private fun fmtF(v: Long?): String =
        if (v == null || v <= 0L || v == 0xFFFFL) "f/—"
        else "f/" + String.format(Locale.US, "%.1f", v / 100.0)

    private fun fmtShutter(v: Long?): String {
        if (v == null || v == 0L) return "—"
        val num = (v shr 16) and 0xFFFF
        val den = v and 0xFFFF
        return when {
            den <= 1L -> "$num\""
            num == 1L -> "1/$den"
            else -> "$num/$den"
        }
    }

    private fun fmtIso(v: Long?): String {
        if (v == null) return "ISO —"
        val iso = v and 0xFFFFFF
        return if (iso == 0xFFFFFFL) "ISO AUTO" else "ISO $iso"
    }

    private fun fmtEv(v: Long?): String =
        if (v == null) "EV —" else "EV " + String.format(Locale.US, "%+.1f", v / 1000.0)

    // ---------------------------------------------------------------- liste d'attente

    private fun refreshPending() {
        val files = (pendingDir.listFiles() ?: emptyArray())
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedByDescending { it.lastModified() }
        selected.retainAll(files.map { it.name }.toSet())

        pendingTitle.text = "En attente d'import (${files.size})"
        pendingBox.removeAllViews()
        pendingEmpty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        for (f in files) pendingBox.addView(pendingRow(f))
        updatePendingButtons(files.size)
    }

    private fun updatePendingButtons(total: Int) {
        importSelBtn.text = "Importer la sélection (${selected.size})"
        importSelBtn.alpha = if (selected.isEmpty()) 0.35f else 1f
        importAllBtn.alpha = if (total == 0) 0.35f else 1f
        selectAllBtn.text = if (total > 0 && selected.size == total) "Tout désélectionner" else "Tout sélectionner"
        selectAllBtn.alpha = if (total == 0) 0.35f else 1f
        sendClientBtn.text = "Envoyer au client (${selected.size})"
        sendClientBtn.alpha = if (selected.isEmpty()) 0.35f else 1f
        deleteBtn.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun pendingRow(f: File): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(CARD, 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val check = CheckBox(this).apply {
            isChecked = f.name in selected
            buttonTintList = ColorStateList.valueOf(TEAL)
        }
        row.addView(check)

        row.addView(thumbFor(f), LinearLayout.LayoutParams(dp(60), dp(60)).apply {
            leftMargin = dp(6); rightMargin = dp(12)
        })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(label(f.name, 14f, TEXT, bold = true))
        col.addView(label(sizeText(f.length()), 12f, MUTED))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val toggle = View.OnClickListener {
            if (f.name in selected) selected.remove(f.name) else selected.add(f.name)
            check.isChecked = f.name in selected
            updatePendingButtons(pendingBox.childCount)
        }
        row.setOnClickListener(toggle)
        check.setOnClickListener(toggle)
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        return row
    }

    private fun thumbFor(f: File): View {
        val lower = f.name.lowercase()
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(0xFF2A211B.toInt(), 12)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
            }
            Thread {
                val bmp = try {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, o)
                    val sample = maxOf(1, maxOf(o.outWidth, o.outHeight) / 240)
                    BitmapFactory.decodeFile(
                        f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }
                    )
                } catch (_: Exception) {
                    null
                }
                if (bmp != null) ui { iv.setImageBitmap(bmp) }
            }.start()
            return iv
        }
        return TextView(this).apply {
            text = "RAW"
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(BROWN, 12)
        }
    }

    private fun sizeText(bytes: Long): String =
        if (bytes >= 1024 * 1024) String.format(Locale.US, "%.1f Mo", bytes / 1048576.0)
        else "${bytes / 1024} Ko"

    private fun selectedFiles(): List<File> =
        selected.map { File(pendingDir, it) }.filter { it.exists() }

    private fun allFiles(): List<File> =
        (pendingDir.listFiles() ?: emptyArray()).filter { it.isFile && !it.name.startsWith(".") }

    private fun importFiles(files: List<File>) {
        if (files.isEmpty()) {
            Toast.makeText(this, "Aucune photo à importer", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            var ok = 0
            for (f in files) {
                if (copyToGallery(f)) {
                    f.delete()
                    addHistory(f.name)
                    ok++
                } else {
                    log("Import échoué : ${f.name}")
                }
            }
            ui {
                refreshPending()
                refreshHistory()
                Toast.makeText(this, "$ok photo(s) importée(s)", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun copyToGallery(f: File): Boolean {
        val lower = f.name.lowercase()
        val isJpeg = lower.endsWith(".jpg") || lower.endsWith(".jpeg")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isJpeg) "image/jpeg" else "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (isJpeg) "Pictures/" else "Download/") + FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection =
            if (isJpeg) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = contentResolver.insert(collection, values) ?: return false
        return try {
            contentResolver.openOutputStream(uri)?.use { out ->
                f.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("flux indisponible")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    // ---------------------------------------------------------------- historique

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun addHistory(name: String) {
        val old = (prefs().getString(KEY_HISTORY, "") ?: "").split("\n").filter { it.isNotBlank() }
        val updated = (listOf("$name|${System.currentTimeMillis()}") + old).take(60)
        prefs().edit().putString(KEY_HISTORY, updated.joinToString("\n")).apply()
    }

    private fun refreshHistory() {
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE)
        val lines = (prefs().getString(KEY_HISTORY, "") ?: "").split("\n").filter { it.isNotBlank() }
        historyView.text = if (lines.isEmpty()) "Aucun import pour l'instant."
        else lines.take(12).joinToString("\n") {
            val parts = it.split("|")
            val t = parts.getOrNull(1)?.toLongOrNull()
            parts[0] + (if (t != null) "   ·   " + fmt.format(Date(t)) else "")
        }
    }

    // ---------------------------------------------------------------- journal

    private fun log(line: String) {
        val full = timeFmt.format(Date()) + "  " + line
        ui {
            logLines.addLast(full)
            while (logLines.size > 300) logLines.removeFirst()
            logView.text = logLines.toList().takeLast(40).joinToString("\n")
        }
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AO Tether journal", logLines.joinToString("\n")))
        Toast.makeText(this, "Journal copié", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- interface

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildUi()
        setState(lastState, lastTitle, lastDetail)
        infoMain.text = lastInfoMain
        infoSub.text = lastInfoSub
        lastBmp?.let { liveImg.setImageBitmap(it) }
        logView.text = logLines.toList().takeLast(40).joinToString("\n")
        refreshPending()
        refreshHistory()
        updateDeliveryLabel()
    }

    private fun isLandscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun createWidgets() {
        dot = View(this)
        statusTitle = label("", 17f, TEXT, bold = true)
        statusDetail = label("", 13f, MUTED).apply { setPadding(0, dp(8), 0, 0) }
        liveImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(0xFF000000.toInt(), 20)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(20).toFloat())
                }
            }
        }
        infoMain = label("f/—   —   ISO —   EV —", 18f, TEXT, bold = true).apply { gravity = Gravity.CENTER }
        infoSub = label("", 12f, MUTED).apply { gravity = Gravity.CENTER }
        pendingTitle = label("En attente d'import (0)", 17f, TEXT, bold = true)
        pendingEmpty = label("Les photos prises avec le boîtier apparaîtront ici.", 14f, MUTED).apply {
            background = rounded(CARD, 18)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(24), dp(18), dp(24))
        }
        pendingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        selectAllBtn = actionButton("Tout sélectionner", filled = false).apply {
            setOnClickListener {
                val names = allFiles().map { it.name }
                if (names.isNotEmpty() && selected.size == names.size) selected.clear()
                else selected.addAll(names)
                refreshPending()
            }
        }
        deliveryLabel = label("", 12f, TEAL).apply { setPadding(0, dp(4), 0, dp(4)) }
        sendClientBtn = actionButton("Envoyer au client (0)", filled = false).apply {
            setOnClickListener {
                if (selected.isEmpty()) {
                    Toast.makeText(this@RemoteActivity, "Coche d'abord des photos", Toast.LENGTH_SHORT).show()
                } else if (Delivery.load(this@RemoteActivity).mode == "off") {
                    Toast.makeText(this@RemoteActivity, "Règle d'abord la Livraison client", Toast.LENGTH_SHORT).show()
                } else {
                    selectedFiles().forEach { Delivery.enqueue(this@RemoteActivity, it) }
                    Toast.makeText(this@RemoteActivity, "Envoi au client lancé", Toast.LENGTH_SHORT).show()
                    updateDeliveryLabel()
                }
            }
        }
        importSelBtn = actionButton("Importer la sélection (0)", filled = true).apply {
            setOnClickListener {
                if (selected.isEmpty()) {
                    Toast.makeText(this@RemoteActivity, "Coche d'abord des photos", Toast.LENGTH_SHORT).show()
                } else importFiles(selectedFiles())
            }
        }
        importAllBtn = actionButton("Tout importer", filled = false).apply {
            setOnClickListener { importFiles(allFiles()) }
        }
        deleteBtn = label("Supprimer la sélection", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            setPadding(0, dp(14), 0, dp(4))
            visibility = View.GONE
            setOnClickListener { confirmDelete() }
        }
        historyView = label("", 13f, MUTED).apply {
            background = rounded(CARD, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        logView = label("", 11f, MUTED).apply {
            typeface = Typeface.MONOSPACE
            background = rounded(CARD, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    private fun updateDeliveryLabel() {
        deliveryLabel.text = Delivery.statusText(this)
    }

    private fun openDelivery() {
        Lock.touch()
        startActivity(Intent(this, DeliveryActivity::class.java))
    }

    private fun linkLabel(text: String, onClick: () -> Unit) = label(text, 13f, TEAL).apply {
        paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        createWidgets()
        if (isLandscape()) buildLandscape() else buildPortrait()
        window.decorView.systemUiVisibility = if (isLandscape()) {
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else View.SYSTEM_UI_FLAG_VISIBLE
    }

    private fun buildLandscape() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(BG)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        // Gauche : moniteur plein format + réglages
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(8) })
        statusTitle.textSize = 14f
        head.addView(statusTitle)
        statusDetail.visibility = View.GONE
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(linkLabel("Réessayer") { if (!running) connect() })
        left.addView(head)
        left.addView(liveImg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(6); bottomMargin = dp(6)
        })
        infoMain.textSize = 16f
        left.addView(infoMain)
        left.addView(infoSub)
        root.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f))

        // Droite : liste d'attente + actions
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(pendingTitle)
        val dl = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dl.addView(deliveryLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dl.addView(linkLabel("Réglages") { openDelivery() })
        right.addView(dl)
        val sv = ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(pendingEmpty, spaced(top = 8))
        list.addView(pendingBox, spaced(top = 8))
        sv.addView(list)
        right.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        right.addView(selectAllBtn, spaced(top = 6, height = 40))
        right.addView(sendClientBtn, spaced(top = 6, height = 40))
        right.addView(importSelBtn, spaced(top = 6, height = 40))
        right.addView(importAllBtn, spaced(top = 6, height = 40))
        right.addView(deleteBtn, spaced(top = 0))
        root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f).apply {
            leftMargin = dp(14)
        })
        setContentView(root)
    }

    private fun buildPortrait() {
        val screen = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(28))
        }
        screen.addView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        root.addView(label("Mode Remote", 24f, TEXT, bold = true))
        root.addView(label("Moniteur, réglages et photos en attente · tourne le téléphone pour le mode paysage", 13f, MUTED))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 22)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(12) })
        row.addView(statusTitle)
        card.addView(row)
        card.addView(statusDetail)
        val links = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        links.addView(linkLabel("Réessayer la connexion") { if (!running) connect() }.apply {
            setPadding(0, dp(12), dp(20), dp(4))
        })
        links.addView(linkLabel("Copier le journal") { copyLog() }.apply { setPadding(0, dp(12), 0, dp(4)) })
        card.addView(links)
        root.addView(card, spaced(top = 18))

        root.addView(liveImg, spaced(top = 14, height = 230))
        root.addView(infoMain, spaced(top = 12))
        root.addView(infoSub, spaced(top = 4))

        root.addView(pendingTitle, spaced(top = 26))
        root.addView(deliveryLabel, spaced(top = 2))
        root.addView(linkLabel("Livraison client : réglages") { openDelivery() }.apply { setPadding(0, dp(4), 0, dp(4)) })
        root.addView(pendingEmpty, spaced(top = 10))
        root.addView(pendingBox, spaced(top = 10))
        root.addView(selectAllBtn, spaced(top = 8, height = 52))
        root.addView(sendClientBtn, spaced(top = 8, height = 52))
        root.addView(importSelBtn, spaced(top = 8, height = 52))
        root.addView(importAllBtn, spaced(top = 8, height = 52))
        root.addView(deleteBtn, spaced(top = 4))

        root.addView(label("Historique des imports", 17f, TEXT, bold = true), spaced(top = 26))
        root.addView(historyView, spaced(top = 10))

        root.addView(label("Journal technique", 17f, TEXT, bold = true), spaced(top = 26))
        root.addView(linkLabel("Copier le journal") { copyLog() }.apply { setPadding(0, dp(6), 0, dp(6)) }, spaced(top = 2))
        root.addView(logView, spaced(top = 6))

        setContentView(screen)
    }

    private fun confirmDelete() {
        val n = selected.size
        AlertDialog.Builder(this)
            .setTitle("Supprimer $n photo(s) ?")
            .setMessage("Elles seront effacées de l'appli. Si le boîtier est réglé sur PC + Appareil, la copie reste sur la carte.")
            .setPositiveButton("Supprimer") { _, _ ->
                selectedFiles().forEach { it.delete() }
                selected.clear()
                refreshPending()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun actionButton(text: String, filled: Boolean) = Button(this).apply {
        this.text = text
        isAllCaps = false
        stateListAnimator = null
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, Typeface.BOLD)
        background = if (filled) {
            GradientDrawable(
                GradientDrawable.Orientation.BL_TR, intArrayOf(ACCENT, BROWN, TEAL)
            ).apply { cornerRadius = dp(16).toFloat() }
        } else {
            GradientDrawable().apply {
                setColor(0x00000000)
                setStroke(dp(2), ACCENT)
                cornerRadius = dp(16).toFloat()
            }
        }
    }

    private fun spaced(top: Int, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (height > 0) dp(height) else height
        ).apply { topMargin = dp(top) }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun setState(state: State, title: String, detail: String) = ui {
        lastState = state; lastTitle = title; lastDetail = detail
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(state.color)
        }
        statusTitle.text = title
        statusDetail.text = detail
        statusDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun ui(block: () -> Unit) = runOnUiThread(block)
}
