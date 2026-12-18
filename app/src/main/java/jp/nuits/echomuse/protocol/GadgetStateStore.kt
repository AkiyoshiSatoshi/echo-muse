package jp.nuits.echomuse.protocol

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class GadgetIdentity(
    val mac: String,
    val pairedNodeId: String? = null,
) {
    val suffix: String
        get() = mac.replace(":", "").takeLast(6)

    val setupNodeId: String
        get() = "gadget-$suffix"

    val nodeId: String
        get() = pairedNodeId ?: setupNodeId

    val deviceId: String
        get() = "hatch-link:$mac"

    val bleName: String
        get() = "MuseGadget${suffix.uppercase()}"

    companion object {
        private val MAC_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
        val NODE_ID_RE = Regex("^[a-z]+-[0-9a-f]{6}$")

        fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac)

        fun generateMac(random: SecureRandom = SecureRandom()): String {
            val octets = ByteArray(6)
            random.nextBytes(octets)
            octets[0] = ((octets[0].toInt() and 0xFC) or 0x02).toByte() // unicast, locally administered
            return octets.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

data class SavedPairing(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val username: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val accessTokenSavedAt: Long,
    val sdkTokenHint: String,
    val nodeId: String,
    val preferredVmId: String = "",
    val pairingId: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("username", username)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("access_token_saved_at", accessTokenSavedAt)
        put("sdk_token_hint", sdkTokenHint)
        put("node_id", nodeId)
        if (preferredVmId.isNotEmpty()) put("preferred_vm_id", preferredVmId)
        if (pairingId.isNotEmpty()) put("pairing_id", pairingId)
    }

    fun ownerKey(): String {
        if (pairingId.isNotEmpty()) return pairingId
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(refreshToken.toByteArray(Charsets.UTF_8))
        return "legacy:" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        fun fromJson(obj: JSONObject): SavedPairing? {
            val access = obj.optString("access_token", "").trim()
            val refresh = obj.optString("refresh_token", "").trim()
            val nodeId = obj.optString("node_id", "").trim()
            if (access.isEmpty() || refresh.isEmpty() || !GadgetIdentity.NODE_ID_RE.matches(nodeId)) {
                return null
            }
            return SavedPairing(
                accessToken = access,
                refreshToken = refresh,
                tokenType = obj.optString("token_type", "device"),
                username = obj.optString("username", ""),
                apiUrl = obj.optString("api_url", ""),
                apiUrlV2 = obj.optString("api_url_v2", ""),
                noiseHost = obj.optString("noise_host", ""),
                accessTokenSavedAt = obj.optLong("access_token_saved_at", 0L),
                sdkTokenHint = obj.optString("sdk_token_hint", "none"),
                nodeId = nodeId,
                preferredVmId = obj.optString("preferred_vm_id", ""),
                pairingId = obj.optString("pairing_id", ""),
            )
        }
    }
}

class GadgetStateStore(private val dir: File) {
    private val lock = Any()

    init {
        dir.mkdirs()
    }

    private val identityFile = File(dir, "identity.json")
    private val pairingFile = File(dir, "pairing.json")
    private val sdkTokenFile = File(dir, "sdk_token")
    private val rotationFile = File(dir, ".rotation.json")

    fun loadOrCreateIdentity(): GadgetIdentity = synchronized(lock) {
        val existingMac = readJson(identityFile)?.optString("mac", "")?.takeIf {
            GadgetIdentity.isValidMac(it)
        }
        val mac = if (existingMac != null) {
            existingMac
        } else {
            val generated = GadgetIdentity.generateMac()
            writeAtomic(identityFile, JSONObject().put("mac", generated).toString(2))
            generated
        }
        val pairing = loadPairing()
        GadgetIdentity(mac = mac, pairedNodeId = pairing?.nodeId)
    }

    fun loadSdkToken(): String? = synchronized(lock) {
        if (!sdkTokenFile.isFile) return null
        val raw = sdkTokenFile.readText(Charsets.UTF_8).trim()
        if (raw.isEmpty()) return null
        validateSdkToken(raw)
        raw
    }

    fun saveSdkToken(token: String) = synchronized(lock) {
        val cleaned = token.trim()
        validateSdkToken(cleaned)
        writeAtomic(sdkTokenFile, cleaned)
    }

    fun clearSdkToken() = synchronized(lock) {
        sdkTokenFile.delete()
    }

    fun loadPairing(): SavedPairing? = synchronized(lock) {
        val obj = readJson(pairingFile) ?: return null
        SavedPairing.fromJson(obj)
    }

    fun saveNewPairing(record: SavedPairing) = synchronized(lock) {
        val withId = if (record.pairingId.isEmpty()) {
            record.copy(pairingId = UUID.randomUUID().toString())
        } else {
            record
        }
        rotationFile.delete()
        writeAtomic(pairingFile, withId.toJson().toString(2))
    }

    fun unpair() = synchronized(lock) {
        rotationFile.delete()
        pairingFile.delete()
    }

    fun pairingMatchesOwner(ownerKey: String): Boolean = synchronized(lock) {
        val current = loadPairing() ?: return false
        current.ownerKey() == ownerKey
    }

    /**
     * Journals the SHA-256 of the refresh token before sending a refresh request.
     * Returns true if an unfinished rotation for this exact refresh token was already recorded.
     */
    fun beginRotation(pairing: SavedPairing): Boolean = synchronized(lock) {
        val hash = sha256Hex(pairing.refreshToken)
        val prev = readJson(rotationFile)?.optString("refresh_sha256", "")
        writeAtomic(rotationFile, JSONObject().put("refresh_sha256", hash).toString(2))
        prev == hash
    }

    fun saveRotatedPairing(expectedBefore: SavedPairing, newAccess: String, newRefresh: String): SavedPairing? =
        synchronized(lock) {
            val current = loadPairing() ?: return null
            if (current.refreshToken != expectedBefore.refreshToken) {
                return null
            }
            val updated = current.copy(
                accessToken = newAccess,
                refreshToken = newRefresh,
                accessTokenSavedAt = System.currentTimeMillis() / 1000L,
                pairingId = current.ownerKey(),
            )
            writeAtomic(pairingFile, updated.toJson().toString(2))
            rotationFile.delete()
            updated
        }

    private fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun writeAtomic(target: File, content: String) {
        dir.mkdirs()
        val tmp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    throw IllegalStateException("Failed to move ${tmp.name} to ${target.name}")
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        // mgst_ plus 43 canonical base64url characters, as issued by gadgets.muse.ai.
        val SDK_TOKEN_RE = Regex("^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")

        fun isValidSdkToken(token: String): Boolean = SDK_TOKEN_RE.matches(token.trim())

        fun validateSdkToken(token: String) {
            if (!isValidSdkToken(token)) {
                throw IllegalArgumentException("SDKトークンの形式が不正です（gadgets.muse.ai の mgst_... トークンを指定してください）")
            }
        }

        fun sdkTokenHint(token: String?): String =
            if (token.isNullOrBlank()) "none" else token.take(12)

        fun sdkTokenFingerprint(token: String?): String {
            if (token.isNullOrBlank()) return "未設定"
            val hash = sha256Hex(token.trim()).take(8)
            return "${token.trim().length}文字 (sha256:$hash)"
        }

        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
