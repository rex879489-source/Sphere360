package com.pano360.viewer

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile

/** Where the image sits on the full sphere, as fractions of the full 360x180 panorama. */
data class PanoGeo(val left: Double, val top: Double, val w: Double, val h: Double) {
    companion object {
        val FULL = PanoGeo(0.0, 0.0, 1.0, 1.0)
    }
}

class PanoInfo(
    val fullW: Int,
    val fullH: Int,
    val cropW: Int,
    val cropH: Int,
    val cropL: Int,
    val cropT: Int
) {
    fun geo(): PanoGeo {
        if (fullW > 0 && fullH > 0 && cropW > 0 && cropH > 0) {
            val w = (cropW.toDouble() / fullW).coerceIn(0.0001, 1.0)
            val h = (cropH.toDouble() / fullH).coerceIn(0.0001, 1.0)
            val l = (cropL.toDouble() / fullW).coerceIn(0.0, 1.0)
            val t = (cropT.toDouble() / fullH).coerceIn(0.0, 1.0)
            return PanoGeo(l, t, w, h)
        }
        return PanoGeo.FULL
    }
}

/**
 * Reads Google Photo Sphere (GPano) XMP metadata straight from the file header.
 * Returns non-null only for equirectangular photospheres.
 */
object PanoMeta {
    private val XMP_HDR = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val MAX_XMP = 2_000_000

    /** Throws IOException on unreadable files; returns null when the file simply is not a photosphere. */
    fun read(file: File): PanoInfo? =
        RandomAccessFile(file, "r").use { raf -> readFrom(raf) }

    private fun readFrom(raf: RandomAccessFile): PanoInfo? {
        val len = raf.length()
        if (len < 16) return null
        val head = ByteArray(12)
        raf.readFully(head)
        val xmp: String? = try {
            when {
                head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> jpegXmp(raf, len)
                isPng(head) -> pngXmp(raf, len)
                isWebp(head) -> webpXmp(raf, len)
                else -> null
            }
        } catch (e: EOFException) {
            null
        }
        return if (xmp == null) null else parse(xmp)
    }

    // ---------- containers ----------

    private fun jpegXmp(raf: RandomAccessFile, len: Long): String? {
        var pos = 2L
        val b = ByteArray(4)
        var guard = 0
        while (pos + 4 <= len && guard++ < 5000) {
            raf.seek(pos)
            raf.readFully(b)
            if ((b[0].toInt() and 0xFF) != 0xFF) {
                pos++
                continue
            }
            val marker = b[1].toInt() and 0xFF
            if (marker == 0xFF) {
                pos++
                continue
            }
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD8) {
                pos += 2
                continue
            }
            if (marker == 0xDA || marker == 0xD9) return null
            val segLen = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            if (segLen < 2) return null
            val payload = segLen - 2
            if (marker == 0xE1 && payload >= XMP_HDR.size) {
                val first = ByteArray(XMP_HDR.size)
                raf.readFully(first)
                if (first.contentEquals(XMP_HDR)) {
                    val rest = ByteArray(payload - XMP_HDR.size)
                    raf.readFully(rest)
                    return String(rest, Charsets.UTF_8)
                }
            }
            pos += 2L + segLen
        }
        return null
    }

    private fun pngXmp(raf: RandomAccessFile, len: Long): String? {
        var pos = 8L
        val h = ByteArray(8)
        var guard = 0
        while (pos + 12 <= len && guard++ < 5000) {
            raf.seek(pos)
            raf.readFully(h)
            val clen = be32(h, 0)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            if (type == "IDAT" || type == "IEND") return null
            if (type == "iTXt" && clen in 1..MAX_XMP.toLong()) {
                val data = ByteArray(clen.toInt())
                raf.readFully(data)
                val key = String(data, 0, minOf(data.size, 17), Charsets.ISO_8859_1)
                if (key.startsWith("XML:com.adobe.xmp")) {
                    val lt = data.indexOf('<'.code.toByte())
                    if (lt >= 0) return String(data, lt, data.size - lt, Charsets.UTF_8)
                }
            }
            pos += 12L + clen
        }
        return null
    }

    private fun webpXmp(raf: RandomAccessFile, len: Long): String? {
        var pos = 12L
        val h = ByteArray(8)
        var guard = 0
        while (pos + 8 <= len && guard++ < 20000) {
            raf.seek(pos)
            raf.readFully(h)
            val fourcc = String(h, 0, 4, Charsets.ISO_8859_1)
            val size = le32(h, 4)
            if (fourcc == "XMP " && size in 1..MAX_XMP.toLong()) {
                val data = ByteArray(size.toInt())
                raf.readFully(data)
                return String(data, Charsets.UTF_8)
            }
            pos += 8L + size + (size and 1L)
        }
        return null
    }

    private fun isPng(h: ByteArray) =
        h[0] == 0x89.toByte() && h[1] == 'P'.code.toByte() && h[2] == 'N'.code.toByte() && h[3] == 'G'.code.toByte()

    private fun isWebp(h: ByteArray) =
        String(h, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(h, 8, 4, Charsets.ISO_8859_1) == "WEBP"

    private fun be32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun le32(b: ByteArray, o: Int): Long =
        ((b[o + 3].toLong() and 0xFF) shl 24) or ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or (b[o].toLong() and 0xFF)

    // ---------- XMP ----------

    fun parse(xml: String): PanoInfo? {
        if (!xml.contains("GPano")) return null
        val proj = value(xml, "ProjectionType")
        val use = value(xml, "UsePanoramaViewer")?.equals("true", ignoreCase = true)
        val isEqui = proj?.equals("equirectangular", ignoreCase = true) == true ||
            (proj == null && use == true)
        if (!isEqui) return null
        return PanoInfo(
            fullW = num(xml, "FullPanoWidthPixels"),
            fullH = num(xml, "FullPanoHeightPixels"),
            cropW = num(xml, "CroppedAreaImageWidthPixels"),
            cropH = num(xml, "CroppedAreaImageHeightPixels"),
            cropL = num(xml, "CroppedAreaLeftPixels"),
            cropT = num(xml, "CroppedAreaTopPixels")
        )
    }

    private fun num(xml: String, name: String): Int =
        value(xml, name)?.toDoubleOrNull()?.toInt() ?: 0

    /** Reads GPano:<name> as either an attribute (name="v") or an element (<name>v</name>). */
    private fun value(xml: String, name: String): String? {
        val needle = "GPano:$name"
        var i = xml.indexOf(needle)
        while (i >= 0) {
            var j = i + needle.length
            while (j < xml.length && xml[j].isWhitespace()) j++
            if (j < xml.length) {
                val c = xml[j]
                if (c == '=') {
                    j++
                    while (j < xml.length && xml[j].isWhitespace()) j++
                    if (j < xml.length && (xml[j] == '"' || xml[j] == '\'')) {
                        val end = xml.indexOf(xml[j], j + 1)
                        if (end > j) return xml.substring(j + 1, end).trim()
                    }
                } else if (c == '>' && i > 0 && xml[i - 1] == '<') {
                    val end = xml.indexOf('<', j + 1)
                    if (end > j) return xml.substring(j + 1, end).trim()
                }
            }
            i = xml.indexOf(needle, i + 1)
        }
        return null
    }
}
