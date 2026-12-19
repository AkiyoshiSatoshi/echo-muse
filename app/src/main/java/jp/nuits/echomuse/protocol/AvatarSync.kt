package jp.nuits.echomuse.protocol

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class AvatarAssets(
    val revision: String = "",
    val stillFile: File? = null,
    val idleClip: File? = null,
    val wakingClip: File? = null,
    val workingClip: File? = null,
    val stillVersion: Long = 0L,
    val idleVersion: Long = 0L,
    val ownerKey: String = "",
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
    private val versionSeq = AtomicLong(0L)
    private val diskLock = Any()
    private val syncMutex = Mutex()

    private data class CachedState(
        val assets: AvatarAssets = AvatarAssets(),
        val stillUrl: String = "",
        val idleUrl: String = "",
        val wakingUrl: String = "",
        val workingUrl: String = "",
    )

    private fun avatarDir(baseDir: File): File = File(baseDir, "avatar")
    private fun manifestFile(baseDir: File): File = File(avatarDir(baseDir), "manifest.json")

    internal fun shouldFetchAsset(
        remoteUrl: String?,
        cachedUrl: String,
        currentFile: File?,
        revision: String,
        cachedRevision: String,
    ): Boolean {
        if (remoteUrl == null) return false
        if (currentFile == null || !currentFile.isFile || currentFile.length() <= 0L) return true
        if (revision.isEmpty() || revision != cachedRevision) return true
        return remoteUrl != cachedUrl
    }

    private fun loadCachedStateLocked(baseDir: File, ownerKey: String): CachedState {
        if (ownerKey.isEmpty()) return CachedState()
        val dir = avatarDir(baseDir)
        val mf = manifestFile(baseDir)
        if (!mf.isFile) return CachedState()
        return try {
            val json = JSONObject(mf.readText(Charsets.UTF_8))
            if (json.optString("owner_key", "") != ownerKey) {
                return CachedState()
            }
            fun mediaFile(name: String, hasKey: String): File? {
                if (!json.optBoolean(hasKey, true)) return null
                return File(dir, name).takeIf { it.isFile && it.length() > 0L }
            }
            val rev = json.optString("revision", "")
            val still = mediaFile("still.bin", "has_still")
            val idle = mediaFile("idle.mp4", "has_idle")
            val waking = mediaFile("waking.mp4", "has_waking")
            val working = mediaFile("working.mp4", "has_working")
            val stillVer = if (still != null) json.optLong("still_version", 0L) else 0L
            val idleVer = if (idle != null) json.optLong("idle_version", 0L) else 0L
            if (stillVer > 0L || idleVer > 0L) {
                versionSeq.updateAndGet { maxOf(it, stillVer, idleVer) }
            }
            CachedState(
                assets = AvatarAssets(
                    revision = rev,
                    stillFile = still,
                    idleClip = idle,
                    wakingClip = waking,
                    workingClip = working,
                    stillVersion = stillVer,
                    idleVersion = idleVer,
                    ownerKey = ownerKey,
                ),
                stillUrl = if (still != null) json.optString("still_url", "") else "",
                idleUrl = if (idle != null) json.optString("idle_url", "") else "",
                wakingUrl = if (waking != null) json.optString("waking_url", "") else "",
                workingUrl = if (working != null) json.optString("working_url", "") else "",
            )
        } catch (_: Exception) {
            CachedState()
        }
    }

    private fun clearCacheLocked(baseDir: File) {
        try {
            avatarDir(baseDir).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    private fun clearCacheUnlessOwnerLocked(baseDir: File, ownerKey: String) {
        if (ownerKey.isEmpty()) {
            clearCacheLocked(baseDir)
            return
        }
        val mf = manifestFile(baseDir)
        val cachedOwner = if (mf.isFile) {
            try {
                JSONObject(mf.readText(Charsets.UTF_8)).optString("owner_key", "")
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
        if (cachedOwner != ownerKey) {
            clearCacheLocked(baseDir)
        }
    }

    fun loadCached(baseDir: File, ownerKey: String): AvatarAssets = synchronized(diskLock) {
        loadCachedStateLocked(baseDir, ownerKey).assets
    }

    fun clearCache(baseDir: File) = synchronized(diskLock) {
        clearCacheLocked(baseDir)
    }

    fun clearCacheUnlessOwner(baseDir: File, ownerKey: String) = synchronized(diskLock) {
        clearCacheUnlessOwnerLocked(baseDir, ownerKey)
    }

    fun reconcileAndLoadCache(baseDir: File, currentOwner: () -> String): Pair<String, AvatarAssets> =
        synchronized(diskLock) {
            val liveOwner = currentOwner()
            clearCacheUnlessOwnerLocked(baseDir, liveOwner)
            liveOwner to loadCachedStateLocked(baseDir, liveOwner).assets
        }

    private fun pickAppearanceUrl(obj: JSONObject?): String? {
        if (obj == null) return null
        for (key in arrayOf("light", "dark")) {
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
            } catch (e: CancellationException) {
                throw e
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
    ): AvatarAssets = syncMutex.withLock {
        if (!session.isOwned()) return@withLock AvatarAssets()
        val cached = synchronized(diskLock) {
            if (!session.isOwned()) return@withLock AvatarAssets()
            clearCacheUnlessOwnerLocked(baseDir, ownerKey)
            loadCachedStateLocked(baseDir, ownerKey)
        }
        val existing = cached.assets
        val (status, body) = try {
            session.request("GET", IDENTITY_PATH, ByteArray(0), gadgetHeaders(), NoiseServiceType.GADGET, 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "GET $IDENTITY_PATH failed: ${e.message}")
            return@withLock existing
        }
        if (status !in 200..299 || body.isEmpty()) {
            Log.w(TAG, "GET $IDENTITY_PATH returned HTTP $status")
            return@withLock existing
        }
        val root = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            return@withLock existing
        }
        if (!root.optBoolean("ok", false)) return@withLock existing
        val result = root.optJSONObject("result") ?: return@withLock existing
        val avatar = result.optJSONObject("avatar") ?: return@withLock existing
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

        if (revision != existing.revision || !existing.hasAnyMedia) {
            Log.i(
                TAG,
                "Identity synced rev=$revision (cached=${existing.revision}) still=${stillUrl != null} idle=${idleUrl != null} waking=${wakingUrl != null} working=${workingUrl != null}"
            )
        }

        if (!session.isOwned()) return@withLock existing
        val dir = avatarDir(baseDir)

        var stillFile = existing.stillFile
        var idleFile = existing.idleClip
        var wakingFile = existing.wakingClip
        var workingFile = existing.workingClip
        var stillVersion = existing.stillVersion
        var idleVersion = existing.idleVersion
        var savedStillUrl = cached.stillUrl
        var savedIdleUrl = cached.idleUrl
        var savedWakingUrl = cached.wakingUrl
        var savedWorkingUrl = cached.workingUrl
        var anyUpdated = false
        var anyDownloadFailed = false

        fun writeManifestLocked(rev: String) {
            stillFile = stillFile?.takeIf { it.isFile && it.length() > 0L }
            idleFile = idleFile?.takeIf { it.isFile && it.length() > 0L }
            wakingFile = wakingFile?.takeIf { it.isFile && it.length() > 0L }
            workingFile = workingFile?.takeIf { it.isFile && it.length() > 0L }
            if (stillFile == null) stillVersion = 0L
            if (idleFile == null) idleVersion = 0L
            val manifest = JSONObject()
                .put("owner_key", ownerKey)
                .put("revision", rev)
                .put("still_url", if (stillFile != null) savedStillUrl else "")
                .put("idle_url", if (idleFile != null) savedIdleUrl else "")
                .put("waking_url", if (wakingFile != null) savedWakingUrl else "")
                .put("working_url", if (workingFile != null) savedWorkingUrl else "")
                .put("has_still", stillFile != null)
                .put("has_idle", idleFile != null)
                .put("has_waking", wakingFile != null)
                .put("has_working", workingFile != null)
                .put("still_version", if (stillFile != null) stillVersion else 0L)
                .put("idle_version", if (idleFile != null) idleVersion else 0L)
            writeAtomic(manifestFile(baseDir), manifest.toString().toByteArray(Charsets.UTF_8))
        }

        if (stillUrl == null) {
            val aborted = synchronized(diskLock) {
                if (!session.isOwned()) return@synchronized true
                clearCacheUnlessOwnerLocked(baseDir, ownerKey)
                val stale = File(dir, "still.bin")
                if (stale.exists()) stale.delete()
                if (stillFile != null || stillVersion != 0L || savedStillUrl.isNotEmpty()) {
                    stillFile = null
                    stillVersion = 0L
                    savedStillUrl = ""
                    anyUpdated = true
                    if (manifestFile(baseDir).isFile) writeManifestLocked(existing.revision)
                }
                false
            }
            if (aborted) return@withLock existing
        } else if (shouldFetchAsset(stillUrl, cached.stillUrl, stillFile, revision, existing.revision)) {
            val bytes = downloadAvatarFile(session, stillUrl, MAX_STILL_BYTES)
            val aborted = synchronized(diskLock) {
                if (!session.isOwned()) return@synchronized true
                clearCacheUnlessOwnerLocked(baseDir, ownerKey)
                if (bytes != null) {
                    dir.mkdirs()
                    val target = File(dir, "still.bin")
                    writeAtomic(target, bytes)
                    stillFile = target
                    stillVersion = versionSeq.incrementAndGet()
                    savedStillUrl = stillUrl
                    anyUpdated = true
                    writeManifestLocked(existing.revision)
                    Log.i(TAG, "Saved avatar still (${bytes.size} bytes, v=$stillVersion)")
                } else {
                    anyDownloadFailed = true
                }
                false
            }
            if (aborted) return@withLock existing
        }

        suspend fun syncClip(
            url: String?,
            cachedUrl: String,
            fileName: String,
            current: File?,
            onSaved: (File?, String, Boolean) -> Unit,
        ): Boolean {
            if (url == null) {
                return synchronized(diskLock) {
                    if (!session.isOwned()) return@synchronized false
                    clearCacheUnlessOwnerLocked(baseDir, ownerKey)
                    val stale = File(dir, fileName)
                    if (stale.exists()) stale.delete()
                    val changed = current != null || cachedUrl.isNotEmpty()
                    onSaved(null, "", changed)
                    if (changed && manifestFile(baseDir).isFile) writeManifestLocked(existing.revision)
                    true
                }
            }
            if (!shouldFetchAsset(url, cachedUrl, current, revision, existing.revision)) {
                return true
            }
            val bytes = downloadAvatarFile(session, url, MAX_CLIP_BYTES)
            return synchronized(diskLock) {
                if (!session.isOwned()) return@synchronized false
                clearCacheUnlessOwnerLocked(baseDir, ownerKey)
                if (bytes == null) {
                    anyDownloadFailed = true
                } else {
                    dir.mkdirs()
                    val target = File(dir, fileName)
                    writeAtomic(target, bytes)
                    onSaved(target, url, true)
                    writeManifestLocked(existing.revision)
                    Log.i(TAG, "Saved avatar clip $fileName (${bytes.size} bytes)")
                }
                true
            }
        }

        if (!syncClip(idleUrl, cached.idleUrl, "idle.mp4", idleFile) { file, savedUrl, changed ->
                idleFile = file
                if (changed) {
                    idleVersion = if (file != null) versionSeq.incrementAndGet() else 0L
                    savedIdleUrl = savedUrl
                    anyUpdated = true
                } else if (file == null) {
                    idleVersion = 0L
                }
            }
        ) return@withLock existing

        if (!syncClip(wakingUrl, cached.wakingUrl, "waking.mp4", wakingFile) { file, savedUrl, changed ->
                wakingFile = file
                if (changed) {
                    savedWakingUrl = savedUrl
                    anyUpdated = true
                }
            }
        ) return@withLock existing

        if (!syncClip(workingUrl, cached.workingUrl, "working.mp4", workingFile) { file, savedUrl, changed ->
                workingFile = file
                if (changed) {
                    savedWorkingUrl = savedUrl
                    anyUpdated = true
                }
            }
        ) return@withLock existing

        val persistedRevision = if (anyDownloadFailed) existing.revision else revision
        val finalAssets = synchronized(diskLock) {
            if (!session.isOwned()) return@withLock existing
            clearCacheUnlessOwnerLocked(baseDir, ownerKey)
            stillFile = stillFile?.takeIf { it.isFile && it.length() > 0L }
            idleFile = idleFile?.takeIf { it.isFile && it.length() > 0L }
            wakingFile = wakingFile?.takeIf { it.isFile && it.length() > 0L }
            workingFile = workingFile?.takeIf { it.isFile && it.length() > 0L }
            if (stillFile == null) stillVersion = 0L
            if (idleFile == null) idleVersion = 0L
            val manifestChanged = anyUpdated ||
                persistedRevision != existing.revision ||
                savedStillUrl != cached.stillUrl ||
                savedIdleUrl != cached.idleUrl ||
                savedWakingUrl != cached.wakingUrl ||
                savedWorkingUrl != cached.workingUrl
            if (manifestChanged) {
                dir.mkdirs()
                writeManifestLocked(persistedRevision)
            }
            AvatarAssets(
                revision = persistedRevision,
                stillFile = stillFile,
                idleClip = idleFile,
                wakingClip = wakingFile,
                workingClip = workingFile,
                stillVersion = stillVersion,
                idleVersion = idleVersion,
                ownerKey = ownerKey,
            )
        }
        if (anyUpdated || persistedRevision != existing.revision) {
            onUpdate(finalAssets)
        }
        finalAssets
    }
}
