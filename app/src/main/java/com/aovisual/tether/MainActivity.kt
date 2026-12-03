package com.aovisual.tether

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.text.TextUtils
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        const val KEY_LAST = "last_import"
        const val RELOCK_AFTER_MS = 60_000L
        const val FOLDER = "AO_Tether"
        const val GALLERY_COUNT = 14
    }

    private enum class State(val color: Int) {
        IDLE(0xFF8A7F77.toInt()),
        READY(0xFF15CB98.toInt()),
        WORKING(0xFFE47F05.toInt()),
        ERROR(0xFFEF4444.toInt())
    }

    // Palette tirée du logo AO Visual : orange, brun, vert
    private val BG = 0xFF100B08.toInt()
    private val CARD = 0xFF1E1713.toInt()
    private val ACCENT = 0xFFE47F05.toInt()
    private val BROWN = 0xFF893300.toInt()
    private val TEAL = 0xFF15CB98.toInt()
    private val TEXT = 0xFFF8F4F0.toInt()
    private val MUTED = 0xFFA89C93.toInt()

    private lateinit var usb: UsbManager
    private lateinit var screen: ScrollView
    private lateinit var dot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var statTotal: TextView
    private lateinit var statSession: TextView
    private lateinit var statLast: TextView
    private lateinit var importBtn: Button
    private lateinit var galleryRow: LinearLayout
    private lateinit var galleryEmpty: TextView

    private var unlocked = false
    private var authInProgress = false
    private var leftAt = 0L
    private var autoImportPending = false
    private var sessionCount = 0

    @Volatile
    private var busy = false

    // ---------------------------------------------------------------- cycle de vie

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        window.statusBarColor = BG
        window.navigationBarColor = BG
        buildUi()
        screen.visibility = View.INVISIBLE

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
        if (!unlocked || expired) askUnlock() else {
            Lock.touch()
            refreshUsb()
        }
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
            Lock.touch()
            screen.visibility = View.VISIBLE
            refreshStats()
            loadRecent()
            refreshUsb()
        } else {
            finish()
        }
    }

    // ---------------------------------------------------------------- verrouillage

    private fun askUnlock() {
        unlocked = false
        screen.visibility = View.INVISIBLE
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val intent = if (km.isDeviceSecure) {
            km.createConfirmDeviceCredentialIntent("AO Tether", "Déverrouille pour accéder à tes photos")
        } else null
        if (intent == null) {
            // Pas de code d'écran : on refuse d'ouvrir l'appli.
            screen.visibility = View.VISIBLE
            setState(
                State.ERROR, "Téléphone non protégé",
                "Active d'abord un code, un schéma ou une empreinte dans les réglages du téléphone."
            )
            setImportEnabled(false)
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
                        setState(State.ERROR, "Accès USB refusé", "Rebranche le boîtier et accepte l'autorisation.")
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
        if (busy) return
        val camera = findCamera()
        if (camera == null) {
            setState(
                State.IDLE, "Boîtier non connecté",
                "Branche l'A7 III avec le câble USB-C.\nRéglage boîtier : Connexion USB = MTP."
            )
            setImportEnabled(false)
            autoImportPending = false
            return
        }
        setState(State.READY, "Boîtier connecté", camera.productName ?: "Sony")
        setImportEnabled(true)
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
        setImportEnabled(false)
        Thread {
            try {
                doImport(camera)
            } catch (e: Exception) {
                setState(State.ERROR, "Import interrompu", e.message ?: "Erreur inconnue")
            } finally {
                busy = false
                ui {
                    progress.visibility = View.GONE
                    progressText.visibility = View.GONE
                    setImportEnabled(findCamera() != null)
                    refreshStats()
                }
                loadRecent()
            }
        }.start()
    }

    private fun doImport(camera: UsbDevice) {
        val conn = usb.openDevice(camera)
        if (conn == null) {
            setState(State.ERROR, "Boîtier inaccessible", "Débranche et rebranche le câble.")
            return
        }
        val mtp = MtpDevice(camera)
        if (!mtp.open(conn)) {
            conn.close()
            setState(State.ERROR, "Le boîtier ne répond pas", "Vérifie : Connexion USB = MTP (ou utilise le Mode Remote si le boîtier est en PC Remote).")
            return
        }
        try {
            setState(State.WORKING, "Lecture de la carte…", "Recherche des nouvelles photos")
            val storages = mtp.storageIds
            if (storages == null || storages.isEmpty()) {
                setState(State.ERROR, "Aucune carte trouvée", "Vérifie que la carte est dans le boîtier.")
                return
            }

            val done = prefs().getStringSet(KEY_DONE, emptySet())!!.toMutableSet()
            val todo = ArrayList<Pair<Int, MtpObjectInfo>>()
            var totalFiles = 0
            var photoCount = 0
            for (storage in storages) {
                for ((handle, info) in listFiles(mtp, storage)) {
                    totalFiles++
                    if (isPhoto(info.name)) {
                        photoCount++
                        if (key(info) !in done) todo.add(handle to info)
                    }
                }
            }
            if (todo.isEmpty()) {
                if (photoCount == 0) {
                    setState(
                        State.ERROR, "Aucune photo trouvée",
                        "Carte(s) lue(s) : ${storages.size}, fichiers vus : $totalFiles. " +
                            "Si la carte contient des photos, envoie-moi cette capture d'écran."
                    )
                } else {
                    setState(
                        State.READY, "Tout est à jour",
                        "Les $photoCount photos de la carte ont déjà été importées."
                    )
                }
                return
            }
            todo.sortBy { it.second.name }

            ui {
                progress.max = todo.size
                progress.progress = 0
                progress.visibility = View.VISIBLE
                progressText.visibility = View.VISIBLE
                progressText.text = "0 / ${todo.size}"
            }

            var ok = 0
            var failed = 0
            for ((i, item) in todo.withIndex()) {
                val (handle, info) = item
                setState(State.WORKING, "Copie en cours…", info.name ?: "")
                if (copyOne(mtp, handle, info)) {
                    done.add(key(info))
                    prefs().edit().putStringSet(KEY_DONE, HashSet(done)).apply()
                    ok++
                    sessionCount++
                } else {
                    failed++
                }
                ui {
                    progress.progress = i + 1
                    progressText.text = "${i + 1} / ${todo.size}"
                }
            }
            prefs().edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
            if (failed == 0) {
                setState(
                    State.READY, "Terminé : $ok photos copiées",
                    "JPEG dans Images › $FOLDER\nRAW dans Fichiers › Téléchargements › $FOLDER"
                )
            } else {
                setState(
                    State.ERROR, "$ok copiées, $failed en échec",
                    "Relance l'import pour réessayer les photos manquantes."
                )
            }
        } finally {
            mtp.close()
        }
    }

    /** Parcourt tous les dossiers de la carte et renvoie (handle, info) pour chaque fichier. */
    private fun listFiles(mtp: MtpDevice, storage: Int): List<Pair<Int, MtpObjectInfo>> {
        val files = ArrayList<Pair<Int, MtpObjectInfo>>()
        val seen = HashSet<Int>()

        fun consider(h: Int) {
            if (!seen.add(h)) return
            val info = try { mtp.getObjectInfo(h) } catch (e: Exception) { null } ?: return
            if (info.format != MtpConstants.FORMAT_ASSOCIATION) files.add(h to info)
        }

        // Méthode 1 : tous les objets de la carte d'un coup (dossiers inclus, quelle que soit la profondeur).
        val all = try { mtp.getObjectHandles(storage, 0, 0) } catch (e: Exception) { null }
        all?.forEach { consider(it) }

        // Méthode 2 : parcours dossier par dossier depuis la racine (0xFFFFFFFF), au cas où la méthode 1 est incomplète.
        val folders = ArrayDeque<Int>()
        val rootHandles = try { mtp.getObjectHandles(storage, 0, -1) } catch (e: Exception) { null }
        rootHandles?.forEach { folders.add(it) }
        val visited = HashSet<Int>()
        while (folders.isNotEmpty()) {
            val h = folders.removeFirst()
            if (!visited.add(h)) continue
            val info = try { mtp.getObjectInfo(h) } catch (e: Exception) { null } ?: continue
            if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                val kids = try { mtp.getObjectHandles(storage, 0, h) } catch (e: Exception) { null }
                kids?.forEach { folders.add(it) }
            } else {
                consider(h)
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

    // ---------------------------------------------------------------- galerie + stats

    private fun refreshStats() {
        statTotal.text = prefs().getStringSet(KEY_DONE, emptySet())!!.size.toString()
        statSession.text = sessionCount.toString()
        val last = prefs().getLong(KEY_LAST, 0L)
        statLast.text = if (last == 0L) "—"
        else SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE).format(Date(last))
    }

    /** Affiche les dernières photos JPEG déjà importées par l'appli. */
    private fun loadRecent() {
        Thread {
            val thumbs = ArrayList<Bitmap>()
            try {
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf("Pictures/$FOLDER%"),
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                )?.use { c ->
                    while (c.moveToNext() && thumbs.size < GALLERY_COUNT) {
                        val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                        try {
                            thumbs.add(contentResolver.loadThumbnail(uri, Size(320, 320), null))
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
            ui {
                galleryRow.removeAllViews()
                if (thumbs.isEmpty()) {
                    galleryEmpty.visibility = View.VISIBLE
                } else {
                    galleryEmpty.visibility = View.GONE
                    for (b in thumbs) galleryRow.addView(thumbView(b))
                }
            }
        }.start()
    }

    private fun thumbView(bitmap: Bitmap): ImageView = ImageView(this).apply {
        setImageBitmap(bitmap)
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
            }
        }
        layoutParams = LinearLayout.LayoutParams(dp(112), dp(112)).apply { rightMargin = dp(8) }
    }

    // ---------------------------------------------------------------- interface

    private fun buildUi() {
        screen = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(36), dp(20), dp(28))
        }
        screen.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // --- Logo AO Visual (bannière)
        val hero = ImageView(this).apply {
            setImageResource(R.drawable.logo_ao)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(26).toFloat())
                }
            }
        }
        root.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190)))

        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(16), 0, 0)
        }
        titles.addView(label("AO Tether", 24f, TEXT, bold = true))
        titles.addView(label("Sony A7 III  →  ton téléphone", 13f, MUTED))
        root.addView(titles)

        // --- Carte d'état
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 22)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dot = View(this)
        statusRow.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(12) })
        statusTitle = label("", 19f, TEXT, bold = true)
        statusRow.addView(statusTitle)
        statusCard.addView(statusRow)

        statusDetail = label("", 14f, MUTED).apply { setPadding(0, dp(10), 0, 0) }
        statusCard.addView(statusDetail)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(TEAL)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF33281F.toInt())
        }
        statusCard.addView(
            progress,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(16) }
        )
        progressText = label("", 13f, MUTED).apply {
            visibility = View.GONE
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        statusCard.addView(progressText)
        root.addView(statusCard, spaced(top = 22))

        // --- Compteurs
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        statTotal = label("0", 22f, TEXT, bold = true)
        statSession = label("0", 22f, TEXT, bold = true)
        statLast = label("—", 17f, TEXT, bold = true)
        stats.addView(statCard(statTotal, "Photos importées"), statWeight(first = true))
        stats.addView(statCard(statSession, "Cette session"), statWeight())
        stats.addView(statCard(statLast, "Dernier import"), statWeight(last = true))
        root.addView(stats, spaced(top = 12))

        // --- Bouton principal
        importBtn = Button(this).apply {
            text = "Importer les nouvelles photos"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.BL_TR,
                intArrayOf(ACCENT, BROWN, TEAL)
            ).apply { cornerRadius = dp(18).toFloat() }
            setOnClickListener { findCamera()?.let { startImport(it) } }
        }
        setImportEnabled(false)
        root.addView(importBtn, spaced(top = 22, height = 58))

        val remoteBtn = Button(this).apply {
            text = "Mode Remote : moniteur + photos en attente"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = GradientDrawable().apply {
                setColor(0x00000000)
                setStroke(dp(2), ACCENT)
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener {
                Lock.touch()
                startActivity(Intent(this@MainActivity, RemoteActivity::class.java))
            }
        }
        root.addView(remoteBtn, spaced(top = 10, height = 54))

        // --- Galerie
        root.addView(label("Dernières photos", 17f, TEXT, bold = true), spaced(top = 30))
        galleryEmpty = label(
            "Les photos importées apparaîtront ici.",
            14f, MUTED
        ).apply {
            background = rounded(CARD, 18)
            setPadding(dp(18), dp(28), dp(18), dp(28))
            gravity = Gravity.CENTER
        }
        root.addView(galleryEmpty, spaced(top = 12))
        galleryRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(galleryRow)
        }
        root.addView(scroller, spaced(top = 12))

        // --- Historique
        root.addView(
            label("Oublier l'historique", 13f, MUTED).apply {
                gravity = Gravity.CENTER
                paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                setPadding(0, dp(28), 0, dp(8))
                setOnClickListener { confirmReset() }
            },
            spaced(top = 8)
        )

        setContentView(screen)
        setState(State.IDLE, "Boîtier non connecté", "")
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Oublier l'historique ?")
            .setMessage("La prochaine fois, toutes les photos de la carte seront recopiées.")
            .setPositiveButton("Oublier") { _, _ ->
                prefs().edit().remove(KEY_DONE).apply()
                refreshStats()
                Toast.makeText(this, "Historique effacé", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun statCard(valueView: TextView, caption: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(CARD, 18)
            setPadding(dp(8), dp(16), dp(8), dp(14))
            valueView.gravity = Gravity.CENTER
            valueView.maxLines = 1
            valueView.ellipsize = TextUtils.TruncateAt.END
            addView(valueView)
            addView(label(caption, 11.5f, MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            })
        }

    private fun statWeight(first: Boolean = false, last: Boolean = false) =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = if (first) 0 else dp(5)
            rightMargin = if (last) 0 else dp(5)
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

    private fun setImportEnabled(enabled: Boolean) = ui {
        importBtn.isEnabled = enabled
        importBtn.alpha = if (enabled) 1f else 0.35f
    }

    private fun setState(state: State, title: String, detail: String) = ui {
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
