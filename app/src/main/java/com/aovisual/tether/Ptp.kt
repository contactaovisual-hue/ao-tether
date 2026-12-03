package com.aovisual.tether

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

open class PtpException(message: String) : Exception(message)

/** Le boîtier n'est pas réglé sur « PC Remote ». */
class NotRemoteModeException : PtpException("Le boîtier n'est pas en mode PC Remote")

class PtpResponse(val code: Int, val params: IntArray, val data: ByteArray?) {
    val ok: Boolean get() = code == 0x2001
    fun codeHex(): String = "0x" + Integer.toHexString(code)
}

/** Lecture d'un tampon PTP (petit-boutiste). Une lecture hors limites lève une exception. */
class PtpReader(private val b: ByteArray, var pos: Int = 0) {
    fun u8(): Int = b[pos++].toInt() and 0xFF

    fun u16(): Int {
        val v = (b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        return v
    }

    fun u32(): Long {
        var v = 0L
        for (i in 0 until 4) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += 4
        return v
    }

    fun u64(): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += 8
        return v
    }

    fun remaining(): Int = b.size - pos

    fun peek16(): Int =
        if (pos + 2 <= b.size) (b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8) else -1

    fun skip(n: Int) {
        pos += n
    }

    fun string(): String {
        val n = u8()
        if (n == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until n) {
            val c = u16()
            if (c != 0) sb.append(c.toChar())
        }
        return sb.toString()
    }

    fun u16Array(): IntArray {
        val n = u32().toInt()
        if (n < 0 || n * 2 > remaining()) throw PtpException("Tableau PTP invalide")
        return IntArray(n) { u16() }
    }
}

/** Transport PTP sur USB (classe « Still Image »). Une seule transaction à la fois. */
class PtpUsb(
    private val usb: UsbManager,
    private val device: UsbDevice,
    private val log: (String) -> Unit
) {
    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var tid = 0
    private var sessionOpen = false
    private val readBuf = ByteArray(16384)

    private fun clearHalt(c: UsbDeviceConnection, ep: UsbEndpoint?) {
        if (ep == null) return
        // CLEAR_FEATURE(ENDPOINT_HALT) sur l'endpoint
        val r = c.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
        log("clearHalt 0x${Integer.toHexString(ep.address)} : $r")
    }

    /** Reprise après un échange interrompu : débloque les endpoints et vide ce qui traîne. */
    fun recover() {
        val c = conn ?: return
        clearHalt(c, epIn)
        clearHalt(c, epOut)
        val buf = ByteArray(65536)
        var n = 0
        while (n < 8 && c.bulkTransfer(epIn, buf, buf.size, 150) > 0) n++
        log("Reprise USB ($n paquets vidés)")
    }

    fun open() {
        var chosen: UsbInterface? = null
        var chosenIn: UsbEndpoint? = null
        var chosenOut: UsbEndpoint? = null
        log(
            "USB : ${device.productName ?: "?"} VID 0x${Integer.toHexString(device.vendorId)} " +
                "PID 0x${Integer.toHexString(device.productId)}, ${device.interfaceCount} interface(s)"
        )
        val classes = ArrayList<Int>()
        for (i in 0 until device.interfaceCount) {
            val itf = device.getInterface(i)
            classes.add(itf.interfaceClass)
            log(
                "  interface ${itf.id} : classe ${itf.interfaceClass}/${itf.interfaceSubclass}/" +
                    "${itf.interfaceProtocol}, ${itf.endpointCount} endpoints"
            )
        }
        // Classe 6 (Still Image / PTP), sinon classe propriétaire 0xFF. Jamais le stockage de masse.
        for (pass in 0..1) {
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                if (pass == 0 && itf.interfaceClass != 6) continue
                if (pass == 1 && itf.interfaceClass != 0xFF) continue
                var ein: UsbEndpoint? = null
                var eout: UsbEndpoint? = null
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) ein = ep else eout = ep
                    }
                }
                if (ein != null && eout != null) {
                    chosen = itf; chosenIn = ein; chosenOut = eout
                    break
                }
            }
            if (chosen != null) break
        }
        if (chosen == null) {
            throw PtpException(
                "Aucune interface PTP sur le boîtier (classes USB : ${classes.joinToString()}). " +
                    "Mets Connexion USB sur PC Remote, puis débranche et rebranche."
            )
        }
        val c = usb.openDevice(device) ?: throw PtpException("Impossible d'ouvrir le boîtier en USB")
        if (!c.claimInterface(chosen, true)) {
            c.close()
            throw PtpException("Interface USB occupée (ferme les autres applis)")
        }
        conn = c
        intf = chosen
        epIn = chosenIn
        epOut = chosenOut
        log(
            "USB : interface ${chosen.id} retenue, bulk in 0x${Integer.toHexString(chosenIn!!.address)} " +
                "(paquet ${chosenIn.maxPacketSize}), out 0x${Integer.toHexString(chosenOut!!.address)} " +
                "(paquet ${chosenOut.maxPacketSize})"
        )
        clearHalt(c, chosenIn)
        clearHalt(c, chosenOut)
    }

    fun close() {
        try {
            intf?.let { conn?.releaseInterface(it) }
        } catch (_: Exception) {
        }
        try {
            conn?.close()
        } catch (_: Exception) {
        }
        conn = null
    }

    /** Requête de classe « Get Device Status » (0x67), envoyée par les logiciels Sony avant la session. */
    fun deviceStatus() {
        val c = conn ?: return
        val buf = ByteArray(4)
        val r = c.controlTransfer(0xA1, 0x67, 0, intf?.id ?: 0, buf, buf.size, 2000)
        log("GetDeviceStatus : $r octets")
    }

    private fun nextTid(): Int = if (!sessionOpen) 0 else ++tid

    @Synchronized
    fun transaction(
        op: Int,
        params: IntArray = IntArray(0),
        sink: OutputStream? = null,
        timeout: Int = 6000
    ): PtpResponse {
        val c = conn ?: throw PtpException("Boîtier déconnecté")
        val myTid = nextTid()
        val len = 12 + 4 * params.size
        val bb = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(len)
        bb.putShort(1)
        bb.putShort(op.toShort())
        bb.putInt(myTid)
        for (p in params) bb.putInt(p)
        val out = bb.array()
        var w = c.bulkTransfer(epOut, out, out.size, 5000)
        if (w != out.size) {
            log("Écriture USB 0x${Integer.toHexString(op)} : résultat $w, nouvel essai après clearHalt")
            clearHalt(c, epOut)
            clearHalt(c, epIn)
            w = c.bulkTransfer(epOut, out, out.size, 5000)
        }
        if (w != out.size) {
            throw PtpException(
                "Le boîtier ne répond pas à la commande 0x${Integer.toHexString(op)} (résultat $w). " +
                    "Vérifie Connexion USB = PC Remote, puis débranche et rebranche le câble."
            )
        }

        var data: ByteArray? = null
        while (true) {
            val ct = readContainer(c, timeout, sink)
            when (ct.type) {
                2 -> data = ct.payload
                3 -> {
                    val rd = ByteBuffer.wrap(ct.payload).order(ByteOrder.LITTLE_ENDIAN)
                    val n = ct.payload.size / 4
                    val ps = IntArray(n) { rd.getInt(it * 4) }
                    if (op == 0x1002 && (ct.code == 0x2001 || ct.code == 0x201E)) sessionOpen = true
                    return PtpResponse(ct.code, ps, data)
                }
                else -> {
                    // Événement ou conteneur inattendu : on l'ignore.
                }
            }
        }
    }

    private class Container(val type: Int, val code: Int, val payload: ByteArray)

    private fun readPacket(c: UsbDeviceConnection, timeout: Int): Int {
        var zeros = 0
        while (true) {
            val r = c.bulkTransfer(epIn, readBuf, readBuf.size, timeout)
            if (r < 0) throw PtpException("Le boîtier ne répond plus (USB)")
            if (r == 0) {
                zeros++
                if (zeros > 8) throw PtpException("Paquets USB vides en boucle")
                continue
            }
            return r
        }
    }

    private fun readContainer(c: UsbDeviceConnection, timeout: Int, sink: OutputStream?): Container {
        val n = readPacket(c, timeout)
        if (n < 12) throw PtpException("Conteneur PTP trop court ($n octets)")
        val bb = ByteBuffer.wrap(readBuf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.getInt(0).toLong() and 0xFFFFFFFFL
        val type = bb.getShort(4).toInt() and 0xFFFF
        val code = bb.getShort(6).toInt() and 0xFFFF
        val total = len - 12
        val toSink = type == 2 && sink != null
        val mem = ByteArrayOutputStream()
        val dest: OutputStream = if (toSink) sink!! else mem

        var got = minOf((n - 12).toLong(), total)
        if (got > 0) dest.write(readBuf, 12, got.toInt())
        while (got < total) {
            val m = readPacket(c, timeout)
            val take = minOf(m.toLong(), total - got).toInt()
            dest.write(readBuf, 0, take)
            got += take
        }
        return Container(type, code, if (toSink) ByteArray(0) else mem.toByteArray())
    }
}

class SonyProp(val code: Int, val type: Int, val current: Long, val values: List<Long>)

/** Protocole Sony « PC Remote » (extensions PTP 0x92xx) pour la série Alpha. */
class SonyCamera(private val ptp: PtpUsb, private val log: (String) -> Unit) {

    private val hShot = 0xFFFFC001L.toInt()
    private val hLive = 0xFFFFC002L.toInt()

    var model: String = ""
        private set
    val props = HashMap<Int, SonyProp>()
    var lastLiveCode = 0
        private set

    fun connect() {
        ptp.open()
        ptp.deviceStatus()
        val di = ptp.transaction(0x1001)
        if (!di.ok || di.data == null) throw PtpException("GetDeviceInfo refusé (${di.codeHex()})")
        val rd = PtpReader(di.data)
        rd.u16(); rd.u32(); rd.u16(); rd.string(); rd.u16()
        val ops = rd.u16Array()
        rd.u16Array(); rd.u16Array(); rd.u16Array(); rd.u16Array()
        val manufacturer = rd.string()
        model = rd.string()
        log("Boîtier : $manufacturer $model (${ops.size} opérations)")
        if (0x9201 !in ops) throw NotRemoteModeException()

        val os = ptp.transaction(0x1002, intArrayOf(1))
        log("OpenSession : ${os.codeHex()}")
        if (!os.ok && os.code != 0x201E) throw PtpException("OpenSession refusé (${os.codeHex()})")

        step("SDIO_Connect 1", 0x9201, intArrayOf(1, 0, 0))
        step("SDIO_Connect 2", 0x9201, intArrayOf(2, 0, 0))
        var ext = ptp.transaction(0x9202, intArrayOf(0xC8))
        log("SDIO_GetExtDeviceInfo(0xC8) : ${ext.codeHex()}, ${ext.data?.size ?: 0} octets")
        if (!ext.ok) {
            ext = ptp.transaction(0x9202, intArrayOf(0x12C))
            log("SDIO_GetExtDeviceInfo(0x12C) : ${ext.codeHex()}, ${ext.data?.size ?: 0} octets")
        }
        step("SDIO_Connect 3", 0x9201, intArrayOf(3, 0, 0))
        refreshProps()
        log("Connexion terminée, ${props.size} propriétés lues")
    }

    private fun step(name: String, op: Int, params: IntArray) {
        val r = ptp.transaction(op, params)
        log("$name : ${r.codeHex()}")
        if (!r.ok) throw PtpException("$name refusé (${r.codeHex()})")
    }

    // ------------------------------------------------------------ propriétés (0x9209)

    private fun valueSize(type: Int): Int = when (type) {
        1, 2 -> 1
        3, 4 -> 2
        5, 6 -> 4
        7, 8 -> 8
        9, 10 -> 16
        else -> 0
    }

    private fun readValue(rd: PtpReader, type: Int): Long {
        if (type == 0xFFFF) {
            rd.string()
            return 0
        }
        if (type and 0x4000 != 0) {
            val elem = valueSize(type and 0x3FFF)
            val n = rd.u32().toInt()
            if (elem == 0 || n < 0 || n.toLong() * elem > rd.remaining()) throw PtpException("Tableau de propriété invalide")
            rd.skip(n * elem)
            return 0
        }
        val size = valueSize(type)
        if (size == 0) throw PtpException("Type de propriété inconnu 0x${Integer.toHexString(type)}")
        var v = 0L
        when (size) {
            1 -> {
                v = rd.u8().toLong()
                if (type == 1 && v > 127) v -= 256
            }
            2 -> {
                v = rd.u16().toLong()
                if (type == 3 && v > 32767) v -= 65536
            }
            4 -> {
                v = rd.u32()
                if (type == 5 && v > 0x7FFFFFFFL) v -= 0x100000000L
            }
            8 -> v = rd.u64()
            else -> rd.skip(16)
        }
        return v
    }

    private fun parseRecord(rd: PtpReader, twoLists: Boolean): SonyProp {
        val code = rd.u16()
        val type = rd.u16()
        rd.u8() // lecture/écriture
        rd.u8() // activé
        readValue(rd, type) // valeur d'usine
        val cur = readValue(rd, type)
        val form = rd.u8()
        val vals = ArrayList<Long>()
        when (form) {
            1 -> {
                readValue(rd, type); readValue(rd, type); readValue(rd, type)
            }
            2 -> {
                val n = rd.u16()
                repeat(n) { vals.add(readValue(rd, type)) }
                if (twoLists) {
                    val n2 = rd.u16()
                    repeat(n2) { readValue(rd, type) }
                }
            }
        }
        return SonyProp(code, type, cur, vals)
    }

    private fun plausibleNext(rd: PtpReader, last: Boolean): Boolean {
        if (last) return true
        val c = rd.peek16()
        return c in 0x5000..0x5FFF || c in 0xD000..0xDFFF
    }

    fun refreshProps() {
        val r = ptp.transaction(0x9209)
        val d = r.data
        if (!r.ok || d == null) {
            log("0x9209 : ${r.codeHex()}")
            return
        }
        val rd = PtpReader(d)
        try {
            val count = rd.u64()
            var i = 0L
            while (i < count) {
                val start = rd.pos
                val last = i == count - 1
                var rec: SonyProp? = null
                try {
                    rec = parseRecord(rd, false)
                    if (!plausibleNext(rd, last)) rec = null
                } catch (_: Exception) {
                    rec = null
                }
                if (rec == null) {
                    rd.pos = start
                    rec = parseRecord(rd, true)
                    if (!plausibleNext(rd, last)) {
                        log("Lecture des propriétés interrompue après $i éléments")
                        break
                    }
                }
                val fin: SonyProp = rec
                props[fin.code] = fin
                i++
            }
        } catch (e: Exception) {
            log("Lecture des propriétés : ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun prop(code: Int): Long? = props[code]?.current

    // ------------------------------------------------------------ live view et photos

    private var liveDirect = false

    fun liveView(): ByteArray? {
        // Chemin rapide : un seul échange USB par image (sans GetObjectInfo).
        if (liveDirect) {
            val r = ptp.transaction(0x1009, intArrayOf(hLive), timeout = 3000)
            val d = r.data
            if (r.ok && d != null) {
                lastLiveCode = 0x2001
                val j = extractJpeg(d)
                if (j != null) return j
            }
            lastLiveCode = r.code
            liveDirect = false
            log("Live view : chemin rapide refusé (0x${Integer.toHexString(r.code)}), retour au mode classique")
        }
        val oi = ptp.transaction(0x1008, intArrayOf(hLive), timeout = 3000)
        if (!oi.ok) {
            lastLiveCode = oi.code
            return null
        }
        val r = ptp.transaction(0x1009, intArrayOf(hLive), timeout = 3000)
        val d = r.data
        if (!r.ok || d == null) {
            lastLiveCode = r.code
            return null
        }
        lastLiveCode = 0x2001
        return extractJpeg(d)
    }

    private fun extractJpeg(d: ByteArray): ByteArray? {
        if (d.size > 10) {
            val rd = PtpReader(d)
            val off = rd.u32().toInt()
            val size = rd.u32().toInt()
            if (off in 8 until d.size - 2 && size > 0 && off.toLong() + size <= d.size &&
                d[off] == 0xFF.toByte() && d[off + 1] == 0xD8.toByte()
            ) {
                return d.copyOfRange(off, off + size)
            }
        }
        // Repli : on cherche le début (FFD8) et la fin (FFD9) du JPEG.
        var s = -1
        for (i in 0 until d.size - 1) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte()) {
                s = i; break
            }
        }
        if (s < 0) return null
        var e = d.size
        for (i in d.size - 2 downTo s) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD9.toByte()) {
                e = i + 2; break
            }
        }
        return d.copyOfRange(s, e)
    }

    /** Photo en mémoire du boîtier ? (propriété ObjectInMemory 0xD215 supérieure à 0x8000) */
    fun shotWaiting(): Boolean = (prop(0xD215) ?: 0L) > 0x8000L

    /** Télécharge la photo en attente dans le boîtier vers le dossier donné. */
    fun fetchShot(dir: File): File? {
        val oi = ptp.transaction(0x1008, intArrayOf(hShot))
        if (!oi.ok || oi.data == null) {
            log("GetObjectInfo photo : ${oi.codeHex()}")
            return null
        }
        var name = ""
        var format = 0
        var size = 0L
        try {
            val rd = PtpReader(oi.data)
            rd.skip(4)
            format = rd.u16()
            rd.skip(2)
            size = rd.u32()
            rd.pos = 52
            name = rd.string()
        } catch (_: Exception) {
        }
        if (name.isBlank()) {
            val ext = if (format == 0x3801) "JPG" else "ARW"
            name = "DSC_" + System.currentTimeMillis() + "." + ext
        }
        var target = File(dir, name)
        if (target.exists()) target = File(dir, System.currentTimeMillis().toString() + "_" + name)
        val tmp = File(dir, ".part_" + target.name)
        log("Réception de $name (${size / 1024} Ko)")
        val ok = try {
            FileOutputStream(tmp).use { out ->
                val r = ptp.transaction(0x1009, intArrayOf(hShot), sink = out, timeout = 30000)
                if (!r.ok) log("GetObject photo : ${r.codeHex()}")
                r.ok
            }
        } catch (e: Exception) {
            log("Réception interrompue : ${e.message}")
            false
        }
        if (!ok) {
            tmp.delete()
            return null
        }
        tmp.renameTo(target)
        return target
    }
}
