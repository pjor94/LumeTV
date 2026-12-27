package it.lumetv.app.data

import android.database.Cursor
import android.database.sqlite.SQLiteStatement
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * records.payload may contain the legacy JSON text or a packed, independently readable VOD row.
 * Blob V1 = version, 24-bit big-endian UTF-8 length, zlib stream (dictionary id and checksum).
 * Keep V1 and its dictionary byte-for-byte stable. The dictionary contains schema literals only.
 */
internal object PlaylistPayload {
    private const val VERSION: Byte = 1
    private const val HEADER = 4
    private const val MAX_SIZE = 2 * 1024 * 1024
    private const val DICTIONARY_V1 = """{"name":"","url":"https:\/\/","tvgId":"","logo":"","groups":[""],"kind":"TV","headers":{},"position":0,"properties":{},"metadata":{"attributes":{"type":"movie","group-title":"","year":"","genre":"","tvg-logo":"https:\/\/","cast":"","backdrop":"","director":"","plot":""},"duration":0,"document":"root","content":"VOD","vodMarker":"NONE","classificationReason":"TYPE","classificationVersion":1,"legacyVod":false}}"""
    private val dictionary = DICTIONARY_V1.toByteArray()

    // A worker can change thread between batches. Bound native zlib state per process, not per thread.
    private class Encoder(level: Int) {
        val deflater = Deflater(level)
        val buffer = ByteArray(2048)
    }
    private val fast = ArrayBlockingQueue<Encoder>(1)
    private val dense = ArrayBlockingQueue<Encoder>(1)
    private val readers = ArrayBlockingQueue<Inflater>(2)

    fun read(cursor: Cursor, index: Int): String = when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
        Cursor.FIELD_TYPE_BLOB -> decode(cursor.getBlob(index))
        else -> invalid()
    }

    fun bind(statement: SQLiteStatement, index: Int, json: String, compress: Boolean, saver: Boolean = false) {
        if (compress) {
            val raw = json.toByteArray()
            if (raw.size <= MAX_SIZE) {
                val packed = pack(raw, saver)
                if (packed.size < raw.size) {
                    statement.bindBlob(index, packed)
                    return
                }
            }
        }
        statement.bindString(index, json)
    }

    fun encode(json: String, saver: Boolean = false): ByteArray = pack(json.toByteArray(), saver)

    private fun pack(raw: ByteArray, saver: Boolean): ByteArray {
        require(raw.size <= MAX_SIZE)
        // Avoid more expensive matching on short titles, which are mostly dictionary hits.
        val compact = saver && raw.size >= 2048
        val pool = if (compact) dense else fast
        val worker = pool.poll() ?: Encoder(if (compact) 4 else Deflater.BEST_SPEED)
        val encoder = worker.deflater
        try {
            val capacity = HEADER + raw.size + raw.size / 16 + 64
            val out = if (capacity <= worker.buffer.size) worker.buffer else ByteArray(capacity)
            out[0] = VERSION
            out[1] = (raw.size ushr 16).toByte()
            out[2] = (raw.size ushr 8).toByte()
            out[3] = raw.size.toByte()
            encoder.setDictionary(dictionary)
            encoder.setInput(raw)
            encoder.finish()
            var pos = HEADER
            while (!encoder.finished()) {
                val count = encoder.deflate(out, pos, out.size - pos)
                if (count == 0) invalid()
                pos += count
            }
            return out.copyOf(pos)
        } finally {
            encoder.reset()
            if (!pool.offer(worker)) encoder.end()
        }
    }

    fun decode(bytes: ByteArray): String {
        if (bytes.size !in (HEADER + 1)..(HEADER + MAX_SIZE + MAX_SIZE / 16 + 64) || bytes[0] != VERSION) invalid()
        val size = ((bytes[1].toInt() and 255) shl 16) or
            ((bytes[2].toInt() and 255) shl 8) or (bytes[3].toInt() and 255)
        if (size > MAX_SIZE) invalid()
        // The extra byte lets us detect expansion past the declared length without growing a buffer.
        val out = ByteArray(size + 1)
        val decoder = readers.poll() ?: Inflater()
        try {
            decoder.setInput(bytes, HEADER, bytes.size - HEADER)
            var usedDictionary = false
            var pos = 0
            while (!decoder.finished()) {
                val count = decoder.inflate(out, pos, out.size - pos)
                if (count > 0) {
                    pos += count
                    if (pos > size) invalid()
                } else if (decoder.needsDictionary() && !usedDictionary) {
                    decoder.setDictionary(dictionary)
                    usedDictionary = true
                } else if (!decoder.finished()) invalid()
            }
            if (!usedDictionary || pos != size || decoder.remaining != 0) invalid()
            return out.decodeToString(0, size, throwOnInvalidSequence = true)
        } catch (_: DataFormatException) {
            invalid()
        } catch (_: IllegalArgumentException) {
            invalid()
        } finally {
            decoder.reset()
            if (!readers.offer(decoder)) decoder.end()
        }
    }

    private fun invalid(): Nothing = throw IOException("Dati della voce della lista non validi.")
}
