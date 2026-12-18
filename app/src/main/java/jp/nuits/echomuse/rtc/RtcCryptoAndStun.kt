package jp.nuits.echomuse.rtc

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------------------
// Media-only Call JOIN (Thrift Compact + self-signed P-256 DTLS identity)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/join.py
// ---------------------------------------------------------------------------

data class JoinOffer(
    val payload: ByteArray,
    val clientUfrag: String,
    val serverUfrag: String,
    val clientPwd: String,
    val serverPwd: String,
    val srtpKey: ByteArray,
    val clientSessionId: String,
    val transactionId: Int,
)

data class JoinAnswer(
    val serverUfrag: String,
    val status: Int?,
    val ipv4: String,
    val ipv6: String,
)

object RtcJoin {
    const val AUDIO_TRACK_ASSISTANT = 1
    const val VIDEO_TRACK_ASSISTANT = 2
    const val VIDEO_TRACK_NONE = 8
    const val DTLS_ACTIVE = 1
    val ENDPOINT_TYPES = mapOf("META_AI" to 2, "HATCH" to 8)
    private const val MAX_RESPONSE_BYTES = 16 * 1024
    private const val MAX_DEPTH = 8
    private const val ICE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+/"
    private val rng = SecureRandom()

    private class ThriftWriter {
        val out = ByteArrayOutputStream()
        private val lastStack = ArrayDeque<Int>().apply { addLast(0) }

        fun resetRoot() {
            lastStack.clear()
            lastStack.addLast(0)
        }

        private fun varint(nInput: Long) {
            var n = nInput
            while (true) {
                val b = (n and 0x7FL).toInt()
                n = n ushr 7
                if (n != 0L) {
                    out.write(b or 0x80)
                } else {
                    out.write(b)
                    return
                }
            }
        }

        private fun field(fid: Int, kind: Int) {
            val last = lastStack.last()
            val delta = fid - last
            if (delta in 1..15) {
                out.write((delta shl 4) or kind)
            } else {
                out.write(kind)
                varint(((fid.toLong() shl 1) xor (fid.toLong() shr 63)) and 0xFFFFFFFFL)
            }
            lastStack[lastStack.lastIndex] = fid
        }

        fun i32(fid: Int, value: Int) {
            field(fid, 5)
            val zz = ((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL
            varint(zz)
        }

        fun boolean(fid: Int, value: Boolean) {
            field(fid, if (value) 1 else 2)
        }

        fun binary(fid: Int, data: ByteArray) {
            field(fid, 8)
            varint(data.size.toLong())
            out.write(data)
        }

        fun binary(fid: Int, text: String) = binary(fid, text.toByteArray(Charsets.UTF_8))

        fun begin(fid: Int) {
            field(fid, 12)
            lastStack.addLast(0)
        }

        fun end() {
            out.write(0)
            lastStack.removeLast()
        }

        fun stop() {
            out.write(0)
        }
    }

    private class ThriftReader(private val data: ByteArray) {
        private var pos = 0
        private var depth = 0

        private fun byte(): Int {
            if (pos >= data.size) throw IllegalArgumentException("truncated thrift message")
            return data[pos++].toInt() and 0xFF
        }

        private fun take(len: Int): ByteArray {
            if (len < 0 || pos + len > data.size) throw IllegalArgumentException("truncated thrift message")
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        private fun varint(): Long {
            var shift = 0
            var result = 0L
            while (shift < 64) {
                val b = byte()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("thrift varint too long")
        }

        private fun checkCount(count: Int): Int {
            if (count < 0 || count > data.size - pos) {
                throw IllegalArgumentException("thrift container larger than message")
            }
            return count
        }

        private fun enter() {
            depth += 1
            if (depth > MAX_DEPTH) throw IllegalArgumentException("thrift message nested too deeply")
        }

        fun struct(): Map<Int, Any?> {
            enter()
            val fields = LinkedHashMap<Int, Any?>()
            var last = 0
            while (true) {
                val hdr = byte()
                if (hdr == 0) {
                    depth -= 1
                    return fields
                }
                val delta = hdr ushr 4
                val kind = hdr and 0x0F
                val fid = if (delta != 0) {
                    last + delta
                } else {
                    val raw = varint()
                    ((raw ushr 1) xor -(raw and 1L)).toInt()
                }
                last = fid
                fields[fid] = readValue(kind, inContainer = false)
            }
        }

        private fun readValue(kind: Int, inContainer: Boolean): Any? = when (kind) {
            1, 2 -> if (inContainer) byte() == 1 else kind == 1
            3 -> byte()
            4, 5, 6 -> {
                val raw = varint()
                (raw ushr 1) xor -(raw and 1L)
            }
            7 -> {
                take(8)
                null
            }
            8 -> take(varint().toInt())
            9, 10 -> {
                val hdr = byte()
                var count = hdr ushr 4
                val elem = hdr and 0x0F
                if (count == 15) count = varint().toInt()
                val safeCount = checkCount(count)
                enter()
                val list = ArrayList<Any?>(safeCount)
                repeat(safeCount) { list.add(readValue(elem, inContainer = true)) }
                depth -= 1
                list
            }
            11 -> {
                val count = checkCount(varint().toInt())
                if (count == 0) emptyMap<Any?, Any?>() else {
                    val kinds = byte()
                    enter()
                    val map = LinkedHashMap<Any?, Any?>(count)
                    repeat(count) {
                        val k = readValue(kinds ushr 4, inContainer = true)
                        val v = readValue(kinds and 0x0F, inContainer = true)
                        map[k] = v
                    }
                    depth -= 1
                    map
                }
            }
            12 -> struct()
            else -> throw IllegalArgumentException("unsupported thrift compact type $kind")
        }
    }

    private fun iceToken(length: Int): String = buildString(length) {
        repeat(length) {
            append(ICE_CHARS[rng.nextInt(ICE_CHARS.length)])
        }
    }

    private fun derLength(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = derLength(content.size)
        return byteArrayOf(tag.toByte()) + lenBytes + content
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x31, out.toByteArray())
    }

    private fun derInt(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray = derTlv(0x03, byteArrayOf(0) + bytes)

    private fun derOid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val tmp = ByteArrayOutputStream()
            tmp.write(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                tmp.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            val rev = tmp.toByteArray().reversedArray()
            out.write(rev)
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun toPem(label: String, der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
    }

    private data class DtlsIdentity(
        val privateKeyPem: String,
        val certPem: String,
        val sha256Fingerprint: String,
    )

    /** Generates an ephemeral self-signed P-256 X.509 certificate + PKCS#8 PEM + sha-256 fingerprint. */
    private fun generateDtlsIdentity(): DtlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()

        val ecdsaSha256Alg = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2))
        val cnAttr = derSeq(derOid(2, 5, 4, 3), derTlv(0x0C, "musegadget".toByteArray(Charsets.UTF_8)))
        val name = derSeq(derSet(cnAttr))
        val nowMs = System.currentTimeMillis()
        val validity = derSeq(
            derUtcTime(Date(nowMs - 86_400_000L)),
            derUtcTime(Date(nowMs + 30L * 86_400_000L)),
        )
        val serial = BigInteger(62, rng).abs().add(BigInteger.ONE)
        val version = derTlv(0xA0, derInt(BigInteger.valueOf(2))) // v3
        val tbsCert = derSeq(
            version,
            derInt(serial),
            ecdsaSha256Alg,
            name,
            validity,
            name,
            kp.public.encoded, // already DER SubjectPublicKeyInfo
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private, rng)
            update(tbsCert)
        }.sign()
        val certDer = derSeq(tbsCert, ecdsaSha256Alg, derBitString(sig))

        val digest = MessageDigest.getInstance("SHA-256").digest(certDer)
        val fp = "sha-256 " + digest.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        return DtlsIdentity(
            privateKeyPem = toPem("PRIVATE KEY", kp.private.encoded),
            certPem = toPem("CERTIFICATE", certDer),
            sha256Fingerprint = fp,
        )
    }

    private fun sessionParams(threadId: String?): ByteArray {
        val w = ThriftWriter()
        w.i32(1, 0)
        w.binary(2, ByteArray(0))
        w.binary(3, ByteArray(0))
        if (!threadId.isNullOrEmpty()) {
            w.binary(4, threadId)
        }
        w.stop()
        return w.out.toByteArray()
    }

    fun buildJoin(
        threadId: String?,
        edgeHost: String,
        edgePort: Int,
        vipType: Int,
        video: Boolean,
    ): JoinOffer {
        val clientUfrag = iceToken(4)
        val serverUfrag = iceToken(16)
        val clientPwd = iceToken(24)
        val serverPwd = iceToken(24)
        val srtpKey = ByteArray(30).also { rng.nextBytes(it) }
        val clientId = generateDtlsIdentity()
        val serverId = generateDtlsIdentity()
        val clientSessionId = (1_000_000_000L + (Math.abs(rng.nextLong()) % 9_000_000_000L)).toString()
        val transactionId = 1 + rng.nextInt(Int.MAX_VALUE - 1)

        val w = ThriftWriter()
        w.binary(1, clientSessionId)
        w.i32(3, transactionId)
        w.stop()
        w.resetRoot()
        w.begin(1) // body.joinRequest
        w.binary(1, clientUfrag)
        w.binary(2, serverUfrag)
        w.begin(3)
        w.binary(1, Base64.getEncoder().encode(srtpKey))
        w.binary(2, clientPwd)
        w.binary(3, serverPwd)
        w.binary(4, serverId.privateKeyPem)
        w.end()
        w.binary(4, clientId.sha256Fingerprint)
        w.binary(5, serverId.certPem)
        w.binary(6, "$edgeHost:$edgePort")
        val params = sessionParams(threadId)
        w.i32(8, DTLS_ACTIVE)
        w.i32(11, AUDIO_TRACK_ASSISTANT)
        w.i32(12, if (video) VIDEO_TRACK_ASSISTANT else VIDEO_TRACK_NONE)
        w.i32(13, vipType)
        w.boolean(14, false)
        w.binary(16, params)
        w.end()
        w.stop()

        return JoinOffer(
            payload = w.out.toByteArray(),
            clientUfrag = clientUfrag,
            serverUfrag = serverUfrag,
            clientPwd = clientPwd,
            serverPwd = serverPwd,
            srtpKey = srtpKey,
            clientSessionId = clientSessionId,
            transactionId = transactionId,
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseJoinResponse(payload: ByteArray): JoinAnswer {
        if (payload.size > MAX_RESPONSE_BYTES) throw IllegalArgumentException("JOIN response is too large")
        val reader = ThriftReader(payload)
        val header = reader.struct()
        val body = reader.struct()
        val answer = body[2] as? Map<Int, Any?>
            ?: throw IllegalArgumentException("JOIN response carried no joinResponse")

        fun text(fid: Int): String {
            val v = answer[fid] ?: return ""
            val bytes = v as? ByteArray ?: throw IllegalArgumentException("malformed joinResponse")
            return String(bytes, Charsets.UTF_8)
        }

        val serverUfrag = text(1)
        if (serverUfrag.isEmpty()) throw IllegalArgumentException("JOIN response carried no server ufrag")
        val status = (header[4] as? Number)?.toInt()
        if (status != null && status != 200) {
            throw IllegalArgumentException("JOIN refused ($status)")
        }
        return JoinAnswer(
            serverUfrag = serverUfrag,
            status = status,
            ipv4 = text(2),
            ipv6 = text(3),
        )
    }
}

// ---------------------------------------------------------------------------
// Minimal STUN for ICE-lite connectivity checks & consent (RFC 5389/8445)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/stun.py
// ---------------------------------------------------------------------------

object RtcStun {
    const val MAGIC = 0x2112A442
    const val BINDING_REQUEST = 0x0001
    const val BINDING_SUCCESS = 0x0101
    private const val USERNAME = 0x0006
    private const val MESSAGE_INTEGRITY = 0x0008
    private const val PRIORITY = 0x0024
    private const val USE_CANDIDATE = 0x0025
    private const val FINGERPRINT = 0x8028
    private const val ICE_CONTROLLING = 0x802A
    private val rng = SecureRandom()

    fun isStun(data: ByteArray): Boolean {
        if (data.size < 20) return false
        if ((data[0].toInt() and 0xFF) >= 2) return false
        val magic = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        return magic == MAGIC
    }

    private fun attr(kind: Int, value: ByteArray): ByteArray {
        val pad = (4 - value.size % 4) % 4
        val buf = ByteBuffer.allocate(4 + value.size + pad).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(kind.toShort())
        buf.putShort(value.size.toShort())
        buf.put(value)
        return buf.array()
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    fun bindingRequest(
        username: String,
        password: String,
        priority: Int,
        tieBreaker: Long,
        nominate: Boolean = true,
    ): Pair<ByteArray, ByteArray> {
        val txid = ByteArray(12).also { rng.nextBytes(it) }
        val attrsOut = ByteArrayOutputStream()
        attrsOut.write(attr(USERNAME, username.toByteArray(Charsets.UTF_8)))
        attrsOut.write(attr(PRIORITY, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(priority).array()))
        attrsOut.write(attr(ICE_CONTROLLING, ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(tieBreaker).array()))
        if (nominate) {
            attrsOut.write(attr(USE_CANDIDATE, ByteArray(0)))
        }
        val baseAttrs = attrsOut.toByteArray()

        fun buildHeader(length: Int): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
            .putShort(BINDING_REQUEST.toShort())
            .putShort(length.toShort())
            .putInt(MAGIC)
            .put(txid)
            .array()

        val macInput = buildHeader(baseAttrs.size + 24) + baseAttrs
        val integrity = hmacSha1(password.toByteArray(Charsets.UTF_8), macInput)
        val attrsWithMi = baseAttrs + attr(MESSAGE_INTEGRITY, integrity)

        val fpHeader = buildHeader(attrsWithMi.size + 8)
        val crc = CRC32().apply {
            update(fpHeader)
            update(attrsWithMi)
        }.value.toInt() xor 0x5354554E
        val attrsFinal = attrsWithMi + attr(FINGERPRINT, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array())
        return (fpHeader + attrsFinal) to txid
    }

    fun parseResponse(data: ByteArray, txid: ByteArray, password: String): Boolean {
        if (!isStun(data)) return false
        for (i in 0 until 12) {
            if (data[8 + i] != txid[i]) return false
        }
        val hdr = ByteBuffer.wrap(data, 0, 4).order(ByteOrder.BIG_ENDIAN)
        val kind = hdr.short.toInt() and 0xFFFF
        val length = hdr.short.toInt() and 0xFFFF
        if (kind != BINDING_SUCCESS || data.size < 20 + length) return false

        var offset = 20
        val end = 20 + length
        while (offset + 4 <= end) {
            val ah = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN)
            val attrKind = ah.short.toInt() and 0xFFFF
            val attrLen = ah.short.toInt() and 0xFFFF
            if (attrKind == MESSAGE_INTEGRITY) {
                if (offset + 24 > data.size || attrLen != 20) return false
                val prefix = data.copyOfRange(0, offset)
                val adjustedLen = offset - 20 + 24
                prefix[2] = ((adjustedLen ushr 8) and 0xFF).toByte()
                prefix[3] = (adjustedLen and 0xFF).toByte()
                val expected = hmacSha1(password.toByteArray(Charsets.UTF_8), prefix)
                val actual = data.copyOfRange(offset + 4, offset + 24)
                return MessageDigest.isEqual(expected, actual)
            }
            offset += 4 + attrLen + ((4 - attrLen % 4) % 4)
        }
        return false
    }
}

// ---------------------------------------------------------------------------
// SRTP / SRTCP AES_CM_128_HMAC_SHA1_80 (RFC 3711)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/srtp.py
// ---------------------------------------------------------------------------

class SrtpException(message: String) : Exception(message)

class SrtpSession(keySalt: ByteArray) {
    companion object {
        const val TAG_LEN = 10
        const val MASTER_KEY_LEN = 16
        const val MASTER_SALT_LEN = 14
        const val MAX_STREAMS = 16
        private val MASK_128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

        internal fun keystream(key: ByteArray, iv: BigInteger, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val ivBytes = toFixedUnsigned(iv, 16)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
            return cipher.doFinal(ByteArray(length))
        }

        internal fun deriveKey(masterKey: ByteArray, masterSalt: ByteArray, label: Int, length: Int): ByteArray {
            val saltInt = BigInteger(1, masterSalt)
            val x = saltInt.xor(BigInteger.valueOf(label.toLong()).shiftLeft(48))
            return keystream(masterKey, x.shiftLeft(16), length)
        }

        private fun toFixedUnsigned(value: BigInteger, size: Int): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(size)
            val srcStart = if (raw.size > size) raw.size - size else 0
            val copyLen = minOf(raw.size, size)
            System.arraycopy(raw, srcStart, out, size - copyLen, copyLen)
            return out
        }

        fun rtpHeaderLen(packet: ByteArray): Int {
            if (packet.size < 12) throw SrtpException("short RTP packet")
            val b0 = packet[0].toInt() and 0xFF
            var length = 12 + 4 * (b0 and 0x0F)
            if ((b0 and 0x10) != 0) {
                if (packet.size < length + 4) throw SrtpException("short RTP extension")
                val extWords = ((packet[length + 2].toInt() and 0xFF) shl 8) or (packet[length + 3].toInt() and 0xFF)
                length += 4 + 4 * extWords
            }
            if (packet.size < length) throw SrtpException("short RTP header")
            return length
        }
    }

    /** Caller must hold [SrtpSession.lock] when invoking [cryptCtr] or [tag]. */
    private class DerivedKeys(masterKey: ByteArray, masterSalt: ByteArray, baseLabel: Int) {
        val enc: ByteArray = deriveKey(masterKey, masterSalt, baseLabel, 16)
        val auth: ByteArray = deriveKey(masterKey, masterSalt, baseLabel + 1, 20)
        val salt: BigInteger = BigInteger(1, deriveKey(masterKey, masterSalt, baseLabel + 2, 14))
        private val encKeySpec = SecretKeySpec(enc, "AES")
        private val ctrCipher = Cipher.getInstance("AES/CTR/NoPadding")
        private val hmac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(auth, "HmacSHA1"))
        }

        fun iv(ssrc: Long, index: Long): BigInteger {
            val ssrcPart = BigInteger.valueOf(ssrc and 0xFFFFFFFFL).shiftLeft(64)
            val idxPart = BigInteger.valueOf(index).shiftLeft(16)
            return salt.shiftLeft(16).xor(ssrcPart).xor(idxPart).and(MASK_128)
        }

        fun cryptCtr(ivValue: BigInteger, data: ByteArray, offset: Int, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            ctrCipher.init(Cipher.ENCRYPT_MODE, encKeySpec, IvParameterSpec(toFixedUnsigned(ivValue, 16)))
            return ctrCipher.doFinal(data, offset, length)
        }

        fun tag(data: ByteArray, rocBytes: ByteArray? = null): ByteArray {
            hmac.reset()
            hmac.update(data)
            if (rocBytes != null) hmac.update(rocBytes)
            return hmac.doFinal().copyOfRange(0, TAG_LEN)
        }
    }

    private class ReplayWindow {
        private var top: Long? = null
        private var seen: Long = 0L

        fun check(index: Long) {
            val curTop = top
            if (curTop == null) {
                top = index
                seen = 1L
            } else if (index > curTop) {
                val shift = index - curTop
                seen = if (shift < 64L) (seen shl shift.toInt()) or 1L else 1L
                top = index
            } else {
                val behind = curTop - index
                if (behind >= 64L || ((seen ushr behind.toInt()) and 1L) != 0L) {
                    throw SrtpException("replayed or stale SRTP packet")
                }
                seen = seen or (1L shl behind.toInt())
            }
        }
    }

    private val lock = Any()
    private val rtpKeys: DerivedKeys
    private val rtcpKeys: DerivedKeys
    private val txRoc = HashMap<Long, Pair<Long, Int>>()
    private val rxRoc = HashMap<Long, Pair<Long, Int>>()
    private val txRtcpIndex = HashMap<Long, Long>()
    private val rxRtpWindow = HashMap<Long, ReplayWindow>()
    private val rxRtcpWindow = HashMap<Long, ReplayWindow>()

    init {
        if (keySalt.size != MASTER_KEY_LEN + MASTER_SALT_LEN) {
            throw SrtpException("SRTP master key+salt must be 30 bytes")
        }
        val key = keySalt.copyOfRange(0, MASTER_KEY_LEN)
        val salt = keySalt.copyOfRange(MASTER_KEY_LEN, keySalt.size)
        rtpKeys = DerivedKeys(key, salt, 0)
        rtcpKeys = DerivedKeys(key, salt, 3)
    }

    private fun window(windows: HashMap<Long, ReplayWindow>, ssrc: Long): ReplayWindow {
        val existing = windows[ssrc]
        if (existing != null) return existing
        if (windows.size >= MAX_STREAMS) throw SrtpException("too many SRTP streams")
        return ReplayWindow().also { windows[ssrc] = it }
    }

    private fun u32(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL

    private fun u16(buf: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(buf, offset, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF

    private fun putU32(value: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()

    fun protectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
        val headerLen = rtpHeaderLen(packet)
        val ssrc = u32(packet, 8)
        val seq = u16(packet, 2)
        val (prevRoc, last) = txRoc[ssrc] ?: (0L to seq)
        var roc = prevRoc
        if (seq < last && last - seq > 0x8000) {
            roc = (roc + 1L) and 0xFFFFFFFFL
        }
        txRoc[ssrc] = roc to seq
        val index = (roc shl 16) or seq.toLong()
        val encPayload = rtpKeys.cryptCtr(rtpKeys.iv(ssrc, index), packet, headerLen, packet.size - headerLen)
        val body = packet.copyOfRange(0, headerLen) + encPayload
        val tag = rtpKeys.tag(body, putU32(roc))
        body + tag
    }

    fun unprotectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 12 + TAG_LEN) throw SrtpException("short SRTP packet")
        val bodyLen = packet.size - TAG_LEN
        val body = packet.copyOfRange(0, bodyLen)
        val tag = packet.copyOfRange(bodyLen, packet.size)
        val headerLen = rtpHeaderLen(body)
        val ssrc = u32(body, 8)
        val seq = u16(body, 2)
        val hadEntry = rxRoc.containsKey(ssrc)
        val (roc, last) = rxRoc[ssrc] ?: (0L to seq)
        var guess = roc
        if (last < 0x8000) {
            if (seq - last > 0x8000) {
                guess = (roc - 1L) and 0xFFFFFFFFL
            }
        } else if (last - 0x8000 > seq) {
            guess = (roc + 1L) and 0xFFFFFFFFL
        }
        val expectedTag = rtpKeys.tag(body, putU32(guess))
        if (!MessageDigest.isEqual(expectedTag, tag)) {
            throw SrtpException("SRTP authentication failed")
        }
        val index = (guess shl 16) or seq.toLong()
        window(rxRtpWindow, ssrc).check(index)
        if (!hadEntry || (guess == roc && seq > last) || guess == ((roc + 1L) and 0xFFFFFFFFL)) {
            rxRoc[ssrc] = guess to seq
        }
        val plain = rtpKeys.cryptCtr(rtpKeys.iv(ssrc, index), body, headerLen, body.size - headerLen)
        body.copyOfRange(0, headerLen) + plain
    }

    fun protectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 8) throw SrtpException("short RTCP packet")
        val ssrc = u32(packet, 4)
        val index = ((txRtcpIndex[ssrc] ?: 0L) + 1L) and 0x7FFFFFFFL
        txRtcpIndex[ssrc] = index
        val encPayload = rtcpKeys.cryptCtr(rtcpKeys.iv(ssrc, index), packet, 8, packet.size - 8)
        val body = packet.copyOfRange(0, 8) + encPayload + putU32(0x80000000L or index)
        body + rtcpKeys.tag(body)
    }

    fun unprotectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 8 + 4 + TAG_LEN) throw SrtpException("short SRTCP packet")
        val bodyWithIdx = packet.copyOfRange(0, packet.size - TAG_LEN)
        val tag = packet.copyOfRange(packet.size - TAG_LEN, packet.size)
        if (!MessageDigest.isEqual(rtcpKeys.tag(bodyWithIdx), tag)) {
            throw SrtpException("SRTCP authentication failed")
        }
        val eIndex = u32(bodyWithIdx, bodyWithIdx.size - 4)
        val body = bodyWithIdx.copyOfRange(0, bodyWithIdx.size - 4)
        val index = eIndex and 0x7FFFFFFFL
        val ssrc = u32(body, 4)
        window(rxRtcpWindow, ssrc).check(index)
        if ((eIndex and 0x80000000L) == 0L) {
            return body
        }
        val plain = rtcpKeys.cryptCtr(rtcpKeys.iv(ssrc, index), body, 8, body.size - 8)
        body.copyOfRange(0, 8) + plain
    }
}
