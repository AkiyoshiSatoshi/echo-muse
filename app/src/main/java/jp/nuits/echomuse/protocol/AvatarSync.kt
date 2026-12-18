package jp.nuits.echomuse.protocol

import android.util.Log
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class AvatarAssets(
    val revision: String = "",
    val stillFile: File? = null,
    val idleClip: File? = null,
    val wakingClip: File? = null,
    val workingClip: File? = null,
) {
    val hasAnyMedia: Boolean
        get() = (stillFile?.isFile == true) || (idleClip?.isFile == true)
}

object AvatarSync {
    private const val TAG = "EchoMuseAvatar"
    private const val IDENTITY_PATH = "/api/gadget/identity"
    private const val AVATAR_PREFIX = "/api/gadget/identity/avatar?"
    private const val RANGE_CHUNK_BYTES = 262_144 // 256 KiB per Range request (< 1 MiB Noise buffer cap)
    private const val MAX_STILL_BYTES = 4 * 1024 * 1024
    private const val MAX_CLIP_BYTES = 8 * 1024 * 1024

    private fun avatarDir(baseDir: File): File = File(baseDir, "avatar")
    private fun manifestFile(baseDir: File): File = File(avatarDir(baseDir), "manifest.json")

    fun loadCached(baseDir: File, ownerKey: String): AvatarAssets {
        val dir = avatarDir(baseDir)
        val mf = manifestFile(baseDir)
        if (!mf.isFile) return AvatarAssets()
        return try {
            val json = JSONObject(mf.readText(Charsets.UTF_8))
            if (json.optString("owner_key", "") != ownerKey) {
                return AvatarAssets()
            }
            val rev = json.optString("revision", "")
            val still = File(dir, "still.bin").takeIf { it.isFile && it.length() > 0 }
            val idle = File(dir, "idle.mp4").takeIf { it.isFile && it.length() > 0 }
            val waking = File(dir, "waking.mp4").takeIf { it.isFile && it.length() > 0 }
            val working = File(dir, "working.mp4").takeIf { it.isFile && it.length() > 0 }
            AvatarAssets(
                revision = rev,
                stillFile = still,
                idleClip = idle,
                wakingClip = waking,
                workingClip = working,
            )
        } catch (_: Exception) {
            AvatarAssets()
        }
    }

    fun clearCache(baseDir: File) {
        try {
            avatarDir(baseDir).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    private fun pickAppearanceUrl(obj: JSONObject?): String? {
        if (obj == null) return null
        for (key in arrayOf("dark", "light")) {
            val url = obj.optString(key, "").trim()
            if (url.startsWith(AVATAR_PREFIX) && url.length < 1024 && !url.contains('\r') && !url.contains('\n')) {
                return url
            }
        }
        return null
    }

    private fun gadgetHeaders(extra: List<NoiseHeader> = emptyList()): List<NoiseHeader> = buildList {
        addAll(extra)
        add(NoiseHeader("x-request-id", UUID.randomUUID().toString()))
        add(NoiseHeader("x-app-id", "musegadget"))
    }

    private suspend fun downloadAvatarFile(
        session: LinkSession,
        path: String,
        maxBytes: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        var offset = 0
        var pendingRetries = 0
        while (offset < maxBytes) {
            val end = (offset + RANGE_CHUNK_BYTES - 1).coerceAtMost(maxBytes - 1)
            val headers = gadgetHeaders(listOf(NoiseHeader("Range", "bytes=$offset-$end")))
            val (status, body) = try {
                session.request("GET", path, ByteArray(0), headers, NoiseServiceType.GADGET, 20_000L)
            } catch (e: Exception) {
                Log.w(TAG, "Avatar chunk failed ($path @ $offset): ${e.message}")
                return null
            }
            when (status) {
                200 -> {
                    if (body.isEmpty() || body.size > maxBytes) return null
                    return body
                }
                206 -> {
                    if (body.isEmpty()) break
                    out.write(body)
                    offset += body.size
                    if (body.size < RANGE_CHUNK_BYTES) break
                }
                416 -> {
                    if (offset > 0) break
                    return null
                }
                202 -> {
                    if (pendingRetries >= 2) return null
                    pendingRetries += 1
                    delay(4000L)
                }
                else -> {
                    Log.w(TAG, "Avatar download HTTP $status for $path")
                    return null
                }
            }
        }
        val bytes = out.toByteArray()
        return if (bytes.isNotEmpty()) bytes else null
    }

    private fun writeAtomic(dest: File, data: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(dest)) {
            dest.writeBytes(data)
            tmp.delete()
        }
    }

    suspend fun sync(
        session: LinkSession,
        baseDir: File,
        ownerKey: String,
        onUpdate: (AvatarAssets) -> Unit,
    ): AvatarAssets {
        val existing = loadCached(baseDir, ownerKey)
        val (status, body) = try {
            session.request("GET", IDENTITY_PATH, ByteArray(0), gadgetHeaders(), NoiseServiceType.GADGET, 15_000L)
        } catch (e: Exception) {
            Log.w(TAG, "GET $IDENTITY_PATH failed: ${e.message}")
            return existing
        }
        if (status !in 200..299 || body.isEmpty()) {
            Log.w(TAG, "GET $IDENTITY_PATH returned HTTP $status")
            return existing
        }
        val root = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            return existing
        }
        if (!root.optBoolean("ok", false)) return existing
        val result = root.optJSONObject("result") ?: return existing
        val avatar = result.optJSONObject("avatar") ?: return existing
        val revision = if (result.has("updated_ms") && !result.isNull("updated_ms")) {
            result.optLong("updated_ms", 0L).toString()
        } else {
            ""
        }

        val stillUrl = pickAppearanceUrl(avatar.optJSONObject("image"))
        val videoVariants = avatar.optJSONObject("video_variants")
        val idleUrl = pickAppearanceUrl(videoVariants?.optJSONObject("idle"))
        val wakingUrl = pickAppearanceUrl(videoVariants?.optJSONObject("waking"))
        val workingUrl = pickAppearanceUrl(videoVariants?.optJSONObject("working"))

        Log.i(
            TAG,
            "Identity synced rev=$revision still=${stillUrl != null} idle=${idleUrl != null} waking=${wakingUrl != null} working=${workingUrl != null}"
        )

        val dir = avatarDir(baseDir)
        dir.mkdirs()

        val revUnchanged = revision.isNotEmpty() && existing.revision == revision
        var stillFile = existing.stillFile
        var idleFile = existing.idleClip
        var wakingFile = existing.wakingClip
        var workingFile = existing.workingClip

        if (stillUrl != null && (!revUnchanged || stillFile == null)) {
            downloadAvatarFile(session, stillUrl, MAX_STILL_BYTES)?.let { bytes ->
                val target = File(dir, "still.bin")
                writeAtomic(target, bytes)
                stillFile = target
                Log.i(TAG, "Saved avatar still (${bytes.size} bytes)")
                onUpdate(AvatarAssets(revision, stillFile, idleFile, wakingFile, workingFile))
            }
        }

        suspend fun fetchClip(url: String?, fileName: String, current: File?): File? {
            if (url == null) return current
            if (revUnchanged && current?.isFile == true) return current
            val bytes = downloadAvatarFile(session, url, MAX_CLIP_BYTES) ?: return current
            val target = File(dir, fileName)
            writeAtomic(target, bytes)
            Log.i(TAG, "Saved avatar clip $fileName (${bytes.size} bytes)")
            return target
        }

        idleFile = fetchClip(idleUrl, "idle.mp4", idleFile)
        if (idleFile != null) {
            onUpdate(AvatarAssets(revision, stillFile, idleFile, wakingFile, workingFile))
        }
        wakingFile = fetchClip(wakingUrl, "waking.mp4", wakingFile)
        workingFile = fetchClip(workingUrl, "working.mp4", workingFile)

        val finalAssets = AvatarAssets(
            revision = revision,
            stillFile = stillFile,
            idleClip = idleFile,
            wakingClip = wakingFile,
            workingClip = workingFile,
        )
        val manifest = JSONObject()
            .put("owner_key", ownerKey)
            .put("revision", revision)
            .put("has_still", stillFile != null)
            .put("has_idle", idleFile != null)
            .put("has_waking", wakingFile != null)
            .put("has_working", workingFile != null)
        writeAtomic(manifestFile(baseDir), manifest.toString().toByteArray(Charsets.UTF_8))
        onUpdate(finalAssets)
        return finalAssets
    }
}
