package studio.walang.noinky.device

import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.util.Log
import java.io.IOException

/**
 * 4-colour battery-less NFC e-paper over IsoDep (Einky keychains and photo frames, and similar panels).
 * The panel reports its size, so this driver takes any 4-colour size: until a panel has been read,
 * [width] and [height] hold the last size seen (200x200, the keychain, at first).
 */
object BwryKeychain : Device {
    override val id = "bwry-200" // kept from the keychain-only driver so saved choices still match
    override val name = "4-colour NFC frame or keychain (size detected)"
    @Volatile override var width = 200
    @Volatile override var height = 200
    override val palette = BwryProtocol.PALETTE

    override fun write(tag: Tag, image: ByteArray, progress: (Int) -> Unit) {
        val iso = IsoDep.get(tag) ?: throw DeviceError("This tag is not a supported 4-colour e-paper screen.")
        try {
            iso.connect()
            iso.timeout = 5000
            val cfg = readConfig(iso)
            // The photo was cropped for another size: don't write, let the user re-crop for this panel.
            if (cfg.width * cfg.height != image.size || cfg.width != width || cfg.height != height) throw FrameDetected(cfg.width, cfg.height)
            val data = BwryProtocol.pack(cfg, image)
            val per = data.size / cfg.sections
            val apdus = (0 until cfg.sections).flatMap { s -> BwryProtocol.sectionApdus(s, data.copyOfRange(s * per, (s + 1) * per)) }
            apdus.forEachIndexed { i, apdu ->
                val r = send(iso, apdu)
                if (!BwryProtocol.isOk(r)) throw DeviceError("The screen rejected the data (${r.hex()}). Try again.")
                progress(UPLOAD_SHARE * (i + 1) / apdus.size)
            }
            iso.timeout = 50000
            waitIdle(iso)
            refresh(iso, progress)
            progress(100)
        } finally {
            runCatching { iso.close() }
        }
    }

    private fun readConfig(iso: IsoDep): BwryProtocol.Config {
        var info = send(iso, BwryProtocol.CMD_CONFIG.unhex())
        if (!BwryProtocol.isOk(info)) {
            // Some cards answer 00D1 only after the auth command.
            send(iso, BwryProtocol.CMD_AUTH.unhex())
            info = send(iso, BwryProtocol.CMD_CONFIG.unhex())
        }
        val mode = send(iso, BwryProtocol.CMD_MODE.unhex())
        return BwryProtocol.parseConfig(info, mode)
            ?: throw UnsupportedScreen("info=${info.hex()} mode=${mode.hex()}")
    }

    // Start the redraw, then poll status: the steady traffic keeps the battery-less panel powered.
    // 019000 = redrawing, 009000 = idle/done.
    private fun refresh(iso: IsoDep, progress: (Int) -> Unit) {
        val r = send(iso, BwryProtocol.refreshApdu(0, withFlag = true)).hex()
        if (!r.endsWith("9000")) throw IOException("refresh refused ($r)")
        val start = System.currentTimeMillis()
        var started = r == "019000"
        while (System.currentTimeMillis() - start < 60_000) {
            Thread.sleep(100)
            val elapsed = System.currentTimeMillis() - start
            progress(minOf(99, UPLOAD_SHARE + ((100 - UPLOAD_SHARE) * elapsed / REDRAW_MS).toInt()))
            when (val s = send(iso, BwryProtocol.STATUS.unhex()).hex()) {
                "019000" -> started = true
                "009000" -> if (started || System.currentTimeMillis() - start > 3000) return
                else -> throw IOException("refresh status $s")
            }
        }
        throw IOException("refresh timed out")
    }

    // The tag drops off the field if refresh arrives while it is still storing a large upload.
    private fun waitIdle(iso: IsoDep) {
        repeat(50) {
            if (send(iso, BwryProtocol.STATUS.unhex()).hex() != "019000") return
            Thread.sleep(100)
        }
    }

    private fun send(iso: IsoDep, apdu: ByteArray): ByteArray {
        val r = iso.transceive(apdu)
        Log.d("Noinky", "> ${apdu.hex().take(40)}  < ${r.hex()}")
        return r
    }

    // Progress bar split: upload is quick, the ~17 s redraw dominates.
    private const val UPLOAD_SHARE = 30
    private const val REDRAW_MS = 18_000L
}
