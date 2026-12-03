package com.aovisual.tether

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Écran « Livraison client » : FTP / FTPS / SFTP ou dossier cloud (Drive, MEGA, Dropbox). */
class DeliveryActivity : Activity() {

    private val BG = 0xFF100B08.toInt()
    private val CARD = 0xFF1E1713.toInt()
    private val ACCENT = 0xFFE47F05.toInt()
    private val BROWN = 0xFF893300.toInt()
    private val TEAL = 0xFF15CB98.toInt()
    private val TEXT = 0xFFF8F4F0.toInt()
    private val MUTED = 0xFFA89C93.toInt()

    private val modes = listOf(
        "off" to "Désactivé",
        "sftp" to "SFTP (sécurisé, recommandé)",
        "ftps" to "FTPS (FTP sécurisé)",
        "ftp" to "FTP simple",
        "folder" to "Dossier cloud (Drive, MEGA, Dropbox…)"
    )
    private var mode = "off"
    private var treeUri = ""

    private lateinit var modeBtn: TextView
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var dir: EditText
    private lateinit var client: EditText
    private lateinit var maxPx: EditText
    private lateinit var quality: EditText
    private lateinit var auto: CheckBox
    private lateinit var folderLabel: TextView
    private lateinit var serverBox: LinearLayout
    private lateinit var folderBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        if (!Lock.valid()) { finish(); return }
        build()
        val c = Delivery.load(this)
        mode = c.mode
        treeUri = c.treeUri
        host.setText(c.host)
        port.setText(if (c.port > 0) c.port.toString() else "")
        user.setText(c.user)
        pass.setText(c.pass)
        dir.setText(c.dir)
        client.setText(c.client)
        maxPx.setText(c.maxPx.toString())
        quality.setText(c.quality.toString())
        auto.isChecked = c.auto
        refreshMode()
    }

    override fun onStart() {
        super.onStart()
        if (Lock.valid()) Lock.touch()
    }

    private fun refreshMode() {
        modeBtn.text = modes.first { it.first == mode }.second + "  ▾"
        serverBox.visibility = if (mode in listOf("ftp", "ftps", "sftp")) View.VISIBLE else View.GONE
        folderBox.visibility = if (mode == "folder") View.VISIBLE else View.GONE
        folderLabel.text = if (treeUri.isBlank()) "Aucun dossier choisi" else "Dossier choisi : " + Uri.parse(treeUri).lastPathSegment
        if (port.text.isNullOrBlank()) port.hint = when (mode) { "sftp" -> "22"; else -> "21" }
    }

    private fun current(): DeliveryConfig = DeliveryConfig(
        mode = mode,
        host = host.text.toString().trim(),
        port = port.text.toString().trim().toIntOrNull() ?: 0,
        user = user.text.toString().trim(),
        pass = pass.text.toString(),
        dir = dir.text.toString().trim(),
        client = client.text.toString().trim(),
        maxPx = (maxPx.text.toString().trim().toIntOrNull() ?: 2000).coerceIn(400, 8000),
        quality = (quality.text.toString().trim().toIntOrNull() ?: 85).coerceIn(40, 100),
        auto = auto.isChecked,
        treeUri = treeUri
    )

    private fun build() {
        val screen = ScrollView(this).apply { setBackgroundColor(BG); overScrollMode = View.OVER_SCROLL_NEVER }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(32))
        }
        screen.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(label("Livraison client", 24f, TEXT, true))
        root.addView(label("Chaque photo reçue est convertie en JPEG et envoyée au client. Tes originaux restent chez toi.", 13f, MUTED))

        root.addView(label("Mode d'envoi", 13f, MUTED), spaced(20))
        modeBtn = label("", 16f, TEXT, true).apply {
            background = rounded(CARD, 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                AlertDialog.Builder(this@DeliveryActivity)
                    .setItems(modes.map { it.second }.toTypedArray()) { _, i -> mode = modes[i].first; refreshMode() }
                    .show()
            }
        }
        root.addView(modeBtn, spaced(6))

        serverBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        host = field("Adresse du serveur (ex. ftp.monclient.com)")
        port = field("Port (vide = par défaut)", InputType.TYPE_CLASS_NUMBER)
        user = field("Identifiant")
        pass = field("Mot de passe", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        dir = field("Dossier distant (ex. /photos/evenement)")
        for (v in listOf(host, port, user, pass, dir)) serverBox.addView(v, spaced(10))
        root.addView(serverBox)

        folderBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        folderLabel = label("", 13f, MUTED)
        folderBox.addView(folderLabel, spaced(12))
        folderBox.addView(button("Choisir le dossier (Drive, MEGA, Dropbox…)", false).apply {
            setOnClickListener {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
                startActivityForResult(i, 77)
            }
        }, spaced(8, 48))
        folderBox.addView(label("Dans le sélecteur, ouvre le menu et choisis Google Drive, MEGA ou Dropbox (leur appli doit être installée).", 12f, MUTED), spaced(8))
        root.addView(folderBox)

        root.addView(label("Nom du client (sous-dossier)", 13f, MUTED), spaced(18))
        client = field("Ex. Mariage-Ali")
        root.addView(client, spaced(6))

        root.addView(label("Taille maximale (pixels) et qualité JPEG", 13f, MUTED), spaced(18))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        maxPx = field("2000", InputType.TYPE_CLASS_NUMBER)
        quality = field("85", InputType.TYPE_CLASS_NUMBER)
        row.addView(maxPx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row.addView(quality, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row, spaced(6))

        auto = CheckBox(this).apply {
            text = "Envoi automatique à chaque photo reçue"
            setTextColor(TEXT)
            isChecked = true
        }
        root.addView(auto, spaced(16))
        root.addView(label("Sans envoi automatique, tu choisis les photos dans la liste d'attente et tu touches « Envoyer au client ».", 12f, MUTED))

        root.addView(button("Tester la connexion", false).apply {
            setOnClickListener {
                val cfg = current()
                Toast.makeText(this@DeliveryActivity, "Test en cours…", Toast.LENGTH_SHORT).show()
                Thread {
                    val err = Delivery.test(this@DeliveryActivity, cfg)
                    runOnUiThread {
                        AlertDialog.Builder(this@DeliveryActivity)
                            .setTitle(if (err == null) "Connexion réussie" else "Échec du test")
                            .setMessage(
                                if (err == null) "Un fichier ao-tether-test.txt a été envoyé chez le client. Tu peux le supprimer."
                                else err
                            )
                            .setPositiveButton("OK", null).show()
                    }
                }.start()
            }
        }, spaced(22, 52))
        root.addView(button("Enregistrer", true).apply {
            setOnClickListener {
                Delivery.save(this@DeliveryActivity, current())
                Toast.makeText(this@DeliveryActivity, "Réglages enregistrés", Toast.LENGTH_SHORT).show()
                finish()
            }
        }, spaced(10, 52))
        setContentView(screen)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        Lock.touch()
        if (requestCode == 77 && resultCode == RESULT_OK && data?.data != null) {
            val u = data.data!!
            try {
                contentResolver.takePersistableUriPermission(
                    u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}
            treeUri = u.toString()
            refreshMode()
        }
    }

    private fun field(hint: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        this.hint = hint
        inputType = type
        setHintTextColor(MUTED)
        setTextColor(TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        background = rounded(CARD, 14)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        isSingleLine = true
    }

    private fun button(text: String, filled: Boolean) = Button(this).apply {
        this.text = text
        isAllCaps = false
        stateListAnimator = null
        setTextColor(0xFFFFFFFF.toInt())
        setTypeface(typeface, Typeface.BOLD)
        background = if (filled) {
            GradientDrawable(GradientDrawable.Orientation.BL_TR, intArrayOf(ACCENT, BROWN, TEAL)).apply { cornerRadius = dp(16).toFloat() }
        } else {
            GradientDrawable().apply { setColor(0x00000000); setStroke(dp(2), ACCENT); cornerRadius = dp(16).toFloat() }
        }
    }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.START
    }

    private fun spaced(top: Int, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (height > 0) dp(height) else height).apply { topMargin = dp(top) }

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
