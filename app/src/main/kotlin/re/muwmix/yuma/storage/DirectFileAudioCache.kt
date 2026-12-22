/*
 * YumaPlayer (2026) | Modified work by official-Arvind
 * GPL-3.0 License | Contributors: see git history
 */

package re.muwmix.yuma.storage

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import androidx.media3.common.C
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import org.json.JSONArray
import org.json.JSONObject
import re.muwmix.yuma.constants.DownloadLocationUriKey
import re.muwmix.yuma.download.sanitizeFileName
import re.muwmix.yuma.playback.engine.extractMediaIdFromCacheKey
import re.muwmix.yuma.utils.PreferenceStore
import re.muwmix.yuma.utils.dataStore
import re.muwmix.yuma.utils.get
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.NavigableSet
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicLong

/**
 * Media3 [Cache] implementation that stores downloaded and cached audio tracks directly
 * as standalone audio files (`.flac`, `.m4a`, `.opus`/`.webm`, `.ogg`) in the user's
 * configured download folder instead of ExoPlayer's chunked `.v3.exo` format.
 *
 * Optionally delegates read-only lookups to a [legacyCache] (e.g. existing `SimpleCache`)
 * so previously downloaded `.exo` tracks keep playing without data loss while all new
 * writes go exclusively to direct audio files.
 */
class DirectFileAudioCache(
    private val context: Context,
    private val directoryProvider: () -> File,
    private val fileNameResolver: (cacheKey: String) -> String?,
    private val maxBytes: Long = -1L,
    private val legacyCache: Cache? = null,
    private val scanMediaStore: Boolean = true,
    private val skipWriteCheck: ((cacheKey: String) -> Boolean)? = null,
) : Cache {
    private data class PendingWrite(
        val key: String,
        val position: Long,
        val targetDir: File,
    )

    private data class KeyEntry(
        val key: String,
        val spans: TreeSet<CacheSpan> = TreeSet(),
        var metadata: SimpleContentMetadata = SimpleContentMetadata.EMPTY,
        var lastTouchMs: Long = System.currentTimeMillis(),
    )
    private class SimpleContentMetadata(
        private val values: Map<String, Any> = emptyMap(),
    ) : ContentMetadata {
        override fun get(
            name: String,
            defaultValue: String?,
        ): String? =
            when (val v = values[name]) {
                is String -> v
                is ByteArray -> String(v, Charsets.UTF_8)
                else -> defaultValue
            }

        override fun get(
            name: String,
            defaultValue: ByteArray?,
        ): ByteArray? =
            when (val v = values[name]) {
                is ByteArray -> v.copyOf()
                is String -> v.toByteArray(Charsets.UTF_8)
                else -> defaultValue
            }

        override fun get(
            name: String,
            defaultValue: Long,
        ): Long =
            when (val v = values[name]) {
                is Long -> v
                is Number -> v.toLong()
                is ByteArray ->
                    if (v.size == 8) {
                        java.nio.ByteBuffer.wrap(v).long
                    } else {
                        defaultValue
                    }
                else -> defaultValue
            }

        override fun contains(name: String): Boolean = values.containsKey(name)

        fun applyMutations(mutations: ContentMetadataMutations): SimpleContentMetadata {
            val next = HashMap<String, Any>(values)
            mutations.removedValues.forEach { next.remove(it) }
            mutations.editedValues.forEach { (k, v) -> next[k] = v }
            return SimpleContentMetadata(next)
        }

        fun withContentLength(length: Long): SimpleContentMetadata {
            val next = HashMap<String, Any>(values)
            next[ContentMetadata.KEY_CONTENT_LENGTH] = length
            return SimpleContentMetadata(next)
        }

        companion object {
            val EMPTY = SimpleContentMetadata()
        }
    }


    private val lock = Object()
    private val entries = HashMap<String, KeyEntry>()
    private val pendingWrites = HashMap<File, PendingWrite>()
    private val lockedKeys = HashSet<String>()
    private val listeners = HashMap<String, MutableList<Cache.Listener>>()
    private val tempNonce = AtomicLong(0L)
    private val uidValue = System.currentTimeMillis()
    @Volatile
    private var released = false
    private var currentBytes = 0L
    private var primaryDir: File = directoryProvider()

    init {
        synchronized(lock) {
            primaryDir.mkdirs()
            loadIndexLocked(primaryDir)
        }
    }

    override fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            persistIndexLocked()
            pendingWrites.keys.forEach { runCatching { it.delete() } }
            pendingWrites.clear()
            lockedKeys.clear()
            lock.notifyAll()
        }
        runCatching { legacyCache?.release() }
    }

    override fun addListener(
        key: String,
        listener: Cache.Listener,
    ): NavigableSet<CacheSpan> {
        synchronized(lock) {
            listeners.getOrPut(key) { mutableListOf() }.add(listener)
            return getCachedSpansLocked(key)
        }
    }

    override fun removeListener(
        key: String,
        listener: Cache.Listener,
    ) {
        synchronized(lock) {
            listeners[key]?.let { list ->
                list.remove(listener)
                if (list.isEmpty()) listeners.remove(key)
            }
        }
    }

    override fun getCachedSpans(key: String): NavigableSet<CacheSpan> {
        synchronized(lock) {
            return getCachedSpansLocked(key)
        }
    }

    private fun getCachedSpansLocked(key: String): NavigableSet<CacheSpan> {
        val direct = entries[key]?.spans
        if (!direct.isNullOrEmpty()) {
            val valid = TreeSet<CacheSpan>()
            val removed = mutableListOf<CacheSpan>()
            for (span in direct) {
                val f = span.file
                if (f != null && f.exists() && f.length() > 0L) {
                    valid.add(span)
                } else {
                    removed.add(span)
                }
            }
            if (removed.isNotEmpty()) {
                removed.forEach {
                    direct.remove(it)
                    currentBytes = (currentBytes - it.length).coerceAtLeast(0L)
                }
                if (direct.isEmpty()) entries.remove(key)
                persistIndexLocked()
            }
            if (valid.isNotEmpty()) return valid
        }
        return runCatching { legacyCache?.getCachedSpans(key) }.getOrNull() ?: TreeSet()
    }

    override fun getKeys(): NavigableSet<String> {
        synchronized(lock) {
            val all = TreeSet<String>(entries.keys)
            runCatching { legacyCache?.keys }.getOrNull()?.let { all.addAll(it) }
            return all
        }
    }

    override fun getCacheSpace(): Long {
        synchronized(lock) {
            val legacyBytes = runCatching { legacyCache?.cacheSpace }.getOrDefault(0L) ?: 0L
            return currentBytes + legacyBytes
        }
    }

    override fun getUid(): Long = uidValue

    override fun startReadWrite(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan {
        synchronized(lock) {
            while (!released) {
                val span = startReadWriteNonBlockingLocked(key, position, length)
                if (span != null) return span
                lock.wait(250L)
            }
            throw Cache.CacheException("Cache has been released")
        }
    }

    override fun startReadWriteNonBlocking(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? {
        synchronized(lock) {
            return startReadWriteNonBlockingLocked(key, position, length)
        }
    }

    private fun startReadWriteNonBlockingLocked(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? {
        // 1. Check direct cache spans first
        val directSpans = getCachedSpansLocked(key)
        val matchingDirect = findCoveringSpan(directSpans, position)
        if (matchingDirect != null) {
            entries[key]?.lastTouchMs = System.currentTimeMillis()
            return matchingDirect
        }

        // 2. If another writer holds this key, caller must wait
        if (key in lockedKeys) {
            return null
        }

        // 3. Check legacy cache (read-only) when not in direct cache
        val legacy = legacyCache
        if (entries[key] == null && legacy != null) {
            val legacySpan = runCatching { legacy.startReadWriteNonBlocking(key, position, length) }.getOrNull()
            if (legacySpan != null) {
                if (legacySpan.isCached) {
                    return legacySpan
                } else {
                    // Never write new .exo files into legacyCache
                    runCatching { legacy.releaseHoleSpan(legacySpan) }
                }
            }
        }

        // 4. Create a hole span and lock the key for writing into DirectFileAudioCache
        val holeLength = computeHoleLength(directSpans, position, length)
        lockedKeys.add(key)
        return CacheSpan(key, position, holeLength, C.TIME_UNSET, null)
    }

    private fun findCoveringSpan(
        spans: NavigableSet<CacheSpan>,
        position: Long,
    ): CacheSpan? {
        for (span in spans) {
            if (span.isCached && span.position <= position && position < span.position + span.length) {
                return span
            }
        }
        return null
    }

    private fun computeHoleLength(
        spans: NavigableSet<CacheSpan>,
        position: Long,
        requestedLength: Long,
    ): Long {
        var nextStart = Long.MAX_VALUE
        for (span in spans) {
            if (span.position > position && span.position < nextStart) {
                nextStart = span.position
            }
        }
        if (nextStart == Long.MAX_VALUE) {
            return requestedLength
        }
        val availableHole = nextStart - position
        return if (requestedLength == C.LENGTH_UNSET.toLong()) {
            availableHole
        } else {
            minOf(requestedLength, availableHole)
        }
    }

    override fun startFile(
        key: String,
        position: Long,
        maxLength: Long,
    ): File {
        synchronized(lock) {
            val dir = resolveActiveDirLocked()
            val tmpDir = File(dir, TMP_DIR_NAME).apply { mkdirs() }
            val nonce = tempNonce.incrementAndGet()
            val safeHash = key.hashCode().toUInt().toString(16)
            val tempFile = File(tmpDir, "${safeHash}_${position}_${nonce}.part")
            pendingWrites[tempFile] = PendingWrite(key = key, position = position, targetDir = dir)
            return tempFile
        }
    }

    override fun commitFile(
        file: File,
        length: Long,
    ) {
        var fileToScan: File? = null
        synchronized(lock) {
            val pending = pendingWrites.remove(file) ?: run {
                runCatching { file.delete() }
                return
            }
            if (length <= 0L || !file.exists() || file.length() <= 0L) {
                runCatching { file.delete() }
                return
            }
            if (skipWriteCheck?.invoke(pending.key) == true) {
                runCatching { file.delete() }
                removeResourceLocked(pending.key)
                return
            }
            val actualLength = file.length()
            val now = System.currentTimeMillis()
            val entry = entries.getOrPut(pending.key) { KeyEntry(key = pending.key) }
            entry.lastTouchMs = now

            if (pending.position == 0L) {
                val ext = detectAudioExtension(file, pending.key)
                val finalFile = allocateFinalAudioFileLocked(pending.targetDir, pending.key, ext)
                if (!moveFile(file, finalFile)) {
                    Timber.tag(TAG).e("Failed to move %s -> %s", file.absolutePath, finalFile.absolutePath)
                    runCatching { file.delete() }
                    return
                }
                replaceOverlappingSpansLocked(entry, 0L, actualLength, keepFile = finalFile)
                val newSpan = CacheSpan(pending.key, 0L, actualLength, now, finalFile)
                entry.spans.add(newSpan)
                currentBytes += actualLength
                fileToScan = finalFile
                notifySpanAddedLocked(newSpan)
                if (ext.equals("flac", ignoreCase = true)) {
                    evictLowerQualitySiblingsLocked(pending.key)
                }
            } else {
                val partialDir = File(pending.targetDir, PARTIAL_DIR_NAME).apply { mkdirs() }
                val safeKey = sanitizeFileName(pending.key).take(80)
                val partialFile = File(partialDir, "${safeKey}_${pending.position}.part")
                if (!moveFile(file, partialFile)) {
                    runCatching { file.delete() }
                    return
                }
                replaceOverlappingSpansLocked(entry, pending.position, actualLength, keepFile = partialFile)
                val newSpan = CacheSpan(pending.key, pending.position, actualLength, now, partialFile)
                entry.spans.add(newSpan)
                currentBytes += actualLength
                notifySpanAddedLocked(newSpan)
                fileToScan = tryCoalesceEntryLocked(entry, pending.targetDir)
            }

            enforceEvictionLocked(protectedKey = pending.key)
            persistIndexLocked()
        }

        if (scanMediaStore && fileToScan != null) {
            val scanFile = fileToScan!!
            val mime = mimeTypeForExtension(scanFile.extension)
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(scanFile.absolutePath), arrayOf(mime), null)
            }
        }
    }

    private fun tryCoalesceEntryLocked(
        entry: KeyEntry,
        targetDir: File,
    ): File? {
        if (entry.spans.size < 2) return null
        val sorted = entry.spans.sortedBy { it.position }
        if (sorted.first().position != 0L) return null

        // Check if spans are contiguous from 0
        var cursor = 0L
        for (span in sorted) {
            if (span.position > cursor) return null
            val end = span.position + span.length
            if (end > cursor) cursor = end
        }
        val knownLen = entry.metadata.get(ContentMetadata.KEY_CONTENT_LENGTH, -1L)
        if (knownLen > 0L && cursor < knownLen) return null

        val firstFile = sorted.first().file ?: return null
        val ext = detectAudioExtension(firstFile, entry.key)
        val tmpMerged = File(File(targetDir, TMP_DIR_NAME).apply { mkdirs() }, "merge_${tempNonce.incrementAndGet()}.$ext")
        val mergedOk =
            runCatching {
                FileOutputStream(tmpMerged).use { out ->
                    var written = 0L
                    val buf = ByteArray(64 * 1024)
                    for (span in sorted) {
                        val f = span.file ?: continue
                        val skip = (written - span.position).coerceAtLeast(0L)
                        if (skip >= span.length) continue
                        FileInputStream(f).use { input ->
                            if (skip > 0L) input.skip(skip)
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                written += r
                            }
                        }
                    }
                }
                true
            }.getOrDefault(false)

        if (!mergedOk || !tmpMerged.exists() || tmpMerged.length() <= 0L) {
            runCatching { tmpMerged.delete() }
            return null
        }

        val finalFile = allocateFinalAudioFileLocked(targetDir, entry.key, ext)
        if (!moveFile(tmpMerged, finalFile)) {
            runCatching { tmpMerged.delete() }
            return null
        }

        val oldSpans = entry.spans.toList()
        oldSpans.forEach { old ->
            entry.spans.remove(old)
            currentBytes = (currentBytes - old.length).coerceAtLeast(0L)
            if (old.file != null && old.file != finalFile) {
                runCatching { old.file?.delete() }
            }
            notifySpanRemovedLocked(old)
        }
        val mergedSpan = CacheSpan(entry.key, 0L, finalFile.length(), System.currentTimeMillis(), finalFile)
        entry.spans.add(mergedSpan)
        currentBytes += mergedSpan.length
        notifySpanAddedLocked(mergedSpan)
        return finalFile
    }

    private fun replaceOverlappingSpansLocked(
        entry: KeyEntry,
        start: Long,
        length: Long,
        keepFile: File,
    ) {
        val end = start + length
        val toRemove =
            entry.spans.filter { span ->
                val spanEnd = span.position + span.length
                span.position < end && spanEnd > start
            }
        toRemove.forEach { old ->
            entry.spans.remove(old)
            currentBytes = (currentBytes - old.length).coerceAtLeast(0L)
            if (old.file != null && old.file != keepFile) {
                runCatching { old.file?.delete() }
            }
            notifySpanRemovedLocked(old)
        }
    }

    override fun releaseHoleSpan(holeSpan: CacheSpan) {
        synchronized(lock) {
            lockedKeys.remove(holeSpan.key)
            lock.notifyAll()
        }
    }

    override fun removeSpan(span: CacheSpan) {
        synchronized(lock) {
            val entry = entries[span.key]
            if (entry != null && entry.spans.remove(span)) {
                currentBytes = (currentBytes - span.length).coerceAtLeast(0L)
                runCatching { span.file?.delete() }
                if (entry.spans.isEmpty()) entries.remove(span.key)
                notifySpanRemovedLocked(span)
                persistIndexLocked()
                return
            }
        }
        runCatching { legacyCache?.removeSpan(span) }
    }

    override fun removeResource(key: String) {
        synchronized(lock) {
            removeResourceLocked(key)
        }
        runCatching { legacyCache?.removeResource(key) }
    }

    private fun removeResourceLocked(key: String) {
        val entry = entries.remove(key) ?: return
        val spansCopy = entry.spans.toList()
        spansCopy.forEach { span ->
            currentBytes = (currentBytes - span.length).coerceAtLeast(0L)
            runCatching { span.file?.delete() }
            notifySpanRemovedLocked(span)
        }
        entry.spans.clear()
        persistIndexLocked()
    }

    private fun evictLowerQualitySiblingsLocked(committedKey: String) {
        val mediaId = extractMediaIdFromCacheKey(committedKey)
        val siblingKeys =
            entries.keys.filter { otherKey ->
                otherKey != committedKey &&
                    extractMediaIdFromCacheKey(otherKey) == mediaId &&
                    entries[otherKey]?.spans?.none { it.file?.extension.equals("flac", ignoreCase = true) } == true
            }
        siblingKeys.forEach { removeResourceLocked(it) }
    }

    override fun isCached(
        key: String,
        position: Long,
        length: Long,
    ): Boolean {
        synchronized(lock) {
            if (length <= 0L) return true
            val cached = getCachedLengthLocked(key, position, length)
            return cached >= length
        }
    }

    override fun getCachedLength(
        key: String,
        position: Long,
        length: Long,
    ): Long {
        synchronized(lock) {
            return getCachedLengthLocked(key, position, length)
        }
    }

    private fun getCachedLengthLocked(
        key: String,
        position: Long,
        length: Long,
    ): Long {
        val spans = getCachedSpansLocked(key)
        if (spans.isEmpty()) {
            return runCatching { legacyCache?.getCachedLength(key, position, length) }.getOrDefault(0L) ?: 0L
        }
        val targetEnd = if (length == C.LENGTH_UNSET.toLong() || position + length < position) Long.MAX_VALUE else position + length
        var cursor = position
        for (span in spans) {
            if (!span.isCached) continue
            val spanEnd = span.position + span.length
            if (spanEnd <= cursor) continue
            if (span.position > cursor) break
            cursor = minOf(spanEnd, targetEnd)
            if (cursor >= targetEnd) break
        }
        return (cursor - position).coerceAtLeast(0L)
    }

    override fun getCachedBytes(
        key: String,
        position: Long,
        length: Long,
    ): Long {
        synchronized(lock) {
            val spans = getCachedSpansLocked(key)
            if (spans.isEmpty()) {
                return runCatching { legacyCache?.getCachedBytes(key, position, length) }.getOrDefault(0L) ?: 0L
            }
            val end = if (length == C.LENGTH_UNSET.toLong() || position + length < position) Long.MAX_VALUE else position + length
            var total = 0L
            for (span in spans) {
                if (!span.isCached) continue
                val overlapStart = maxOf(position, span.position)
                val overlapEnd = minOf(end, span.position + span.length)
                if (overlapEnd > overlapStart) {
                    total += (overlapEnd - overlapStart)
                }
            }
            return total
        }
    }

    override fun applyContentMetadataMutations(
        key: String,
        mutations: ContentMetadataMutations,
    ) {
        synchronized(lock) {
            val entry = entries.getOrPut(key) { KeyEntry(key = key) }
            entry.metadata = entry.metadata.applyMutations(mutations)
            persistIndexLocked()
        }
    }

    override fun getContentMetadata(key: String): ContentMetadata {
        synchronized(lock) {
            val entry = entries[key]
            if (entry != null) {
                val metaLen = entry.metadata.get(ContentMetadata.KEY_CONTENT_LENGTH, -1L)
                if (metaLen > 0L) return entry.metadata
                val firstSpan = entry.spans.firstOrNull { it.position == 0L && it.isCached }
                if (firstSpan != null && entry.spans.size == 1) {
                    val mutations = ContentMetadataMutations().apply {
                        ContentMetadataMutations.setContentLength(this, firstSpan.length)
                    }
                    entry.metadata = entry.metadata.applyMutations(mutations)
                    return entry.metadata
                }
                return entry.metadata
            }
        }
        return runCatching { legacyCache?.getContentMetadata(key) }.getOrNull() ?: SimpleContentMetadata.EMPTY
    }

    private fun resolveActiveDirLocked(): File {
        val resolved = directoryProvider()
        if (resolved.canonicalPath != primaryDir.canonicalPath) {
            resolved.mkdirs()
            primaryDir = resolved
        } else if (!primaryDir.exists()) {
            primaryDir.mkdirs()
        }
        return primaryDir
    }

    private fun allocateFinalAudioFileLocked(
        targetDir: File,
        key: String,
        ext: String,
    ): File {
        targetDir.mkdirs()
        // If this exact key already has a committed non-partial file in targetDir with same ext, reuse it
        entries[key]?.spans?.firstOrNull { span ->
            val f = span.file
            f != null && f.parentFile?.canonicalPath == targetDir.canonicalPath && f.extension.equals(ext, ignoreCase = true)
        }?.file?.let { return it }

        val mediaId = extractMediaIdFromCacheKey(key)
        val rawName = runCatching { fileNameResolver(key) }.getOrNull()?.takeIf { it.isNotBlank() } ?: mediaId
        val base = sanitizeFileName(rawName)
        var candidate = File(targetDir, "$base.$ext")

        val isOwnedByOtherKey = { file: File ->
            entries.values.any { other ->
                other.key != key && other.spans.any { it.file?.canonicalPath == file.canonicalPath }
            }
        }
        if (candidate.exists() && isOwnedByOtherKey(candidate)) {
            val shortId = sanitizeFileName(mediaId).take(8)
            candidate = File(targetDir, "$base [$shortId].$ext")
        }
        var suffix = 2
        while (candidate.exists() && isOwnedByOtherKey(candidate)) {
            candidate = File(targetDir, "$base ($suffix).$ext")
            suffix++
        }
        return candidate
    }

    private fun enforceEvictionLocked(protectedKey: String) {
        if (maxBytes <= 0L || currentBytes <= maxBytes) return
        val candidates =
            entries.values
                .filter { it.key != protectedKey && it.key !in lockedKeys }
                .sortedBy { it.lastTouchMs }
        for (candidate in candidates) {
            if (currentBytes <= maxBytes) break
            entries.remove(candidate.key)
            candidate.spans.toList().forEach { span ->
                currentBytes = (currentBytes - span.length).coerceAtLeast(0L)
                runCatching { span.file?.delete() }
                notifySpanRemovedLocked(span)
            }
            candidate.spans.clear()
        }
    }

    private fun notifySpanAddedLocked(span: CacheSpan) {
        listeners[span.key]?.toList()?.forEach { listener ->
            runCatching { listener.onSpanAdded(this, span) }
        }
    }

    private fun notifySpanRemovedLocked(span: CacheSpan) {
        listeners[span.key]?.toList()?.forEach { listener ->
            runCatching { listener.onSpanRemoved(this, span) }
        }
    }

    private fun loadIndexLocked(dir: File) {
        val indexFile = File(dir, INDEX_FILE_NAME)
        if (!indexFile.exists()) return
        runCatching {
            val root = JSONObject(indexFile.readText())
            val keysObj = root.optJSONObject("keys") ?: return
            val iter = keysObj.keys()
            while (iter.hasNext()) {
                val key = iter.next()
                val item = keysObj.optJSONObject(key) ?: continue
                val contentLen = item.optLong("contentLength", -1L)
                val lastTouch = item.optLong("lastTouch", System.currentTimeMillis())
                val spansArr = item.optJSONArray("spans") ?: continue
                val entry = KeyEntry(key = key, lastTouchMs = lastTouch)
                if (contentLen > 0L) {
                    entry.metadata = entry.metadata.withContentLength(contentLen)
                }
                for (i in 0 until spansArr.length()) {
                    val s = spansArr.optJSONObject(i) ?: continue
                    val pos = s.optLong("pos", 0L)
                    val filePath = s.optString("file", "")
                    if (filePath.isBlank()) continue
                    val file = if (filePath.startsWith("/")) File(filePath) else File(dir, filePath)
                    if (!file.exists() || file.length() <= 0L) continue
                    val actualLen = file.length()
                    entry.spans.add(CacheSpan(key, pos, actualLen, lastTouch, file))
                    currentBytes += actualLen
                }
                if (entry.spans.isNotEmpty()) {
                    entries[key] = entry
                }
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to load direct audio cache index in %s", dir.absolutePath)
        }
    }

    private fun persistIndexLocked() {
        runCatching {
            primaryDir.mkdirs()
            val keysObj = JSONObject()
            for ((key, entry) in entries) {
                if (entry.spans.isEmpty()) continue
                val item = JSONObject()
                val contentLen = entry.metadata.get(ContentMetadata.KEY_CONTENT_LENGTH, -1L)
                if (contentLen > 0L) item.put("contentLength", contentLen)
                item.put("lastTouch", entry.lastTouchMs)
                val spansArr = JSONArray()
                for (span in entry.spans) {
                    val f = span.file ?: continue
                    val relPath =
                        runCatching {
                            val rel = f.canonicalFile.relativeTo(primaryDir.canonicalFile).path
                            if (rel.startsWith("..")) f.absolutePath else rel
                        }.getOrDefault(f.absolutePath)
                    spansArr.put(
                        JSONObject()
                            .put("pos", span.position)
                            .put("len", span.length)
                            .put("file", relPath),
                    )
                }
                if (spansArr.length() > 0) {
                    item.put("spans", spansArr)
                    keysObj.put(key, item)
                }
            }
            val root = JSONObject().put("keys", keysObj)
            val tmp = File(primaryDir, "$INDEX_FILE_NAME.tmp")
            val target = File(primaryDir, INDEX_FILE_NAME)
            tmp.writeText(root.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString())
                tmp.delete()
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to persist direct audio cache index")
        }
    }

    companion object {
        private const val TAG = "DirectFileAudioCache"
        private const val INDEX_FILE_NAME = ".yuma_direct_index.json"
        private const val TMP_DIR_NAME = ".tmp"
        private const val PARTIAL_DIR_NAME = ".partial"
        private const val CACHE_SUBDIR_NAME = "Cache"

        fun resolveDownloadDirectory(context: Context): File {
            val configuredUri =
                PreferenceStore.get(DownloadLocationUriKey)?.takeIf(String::isNotBlank)
                    ?: runCatching { context.dataStore.get(DownloadLocationUriKey, "") }.getOrDefault("")
            val fromSaf = safTreeUriToFile(configuredUri)
            if (fromSaf != null && ensureWritable(fromSaf)) {
                return fromSaf
            }
            val defaultPublic =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    "YumaPlayer",
                )
            if (ensureWritable(defaultPublic)) {
                return defaultPublic
            }
            return StorageLocationRepository.cacheDirectory(context, StorageFolderKind.DOWNLOADS)
        }

        fun resolveCacheDirectory(context: Context): File {
            val downloadDir = resolveDownloadDirectory(context)
            val cacheSubdir = File(downloadDir, CACHE_SUBDIR_NAME)
            if (ensureWritable(cacheSubdir)) {
                return cacheSubdir
            }
            return StorageLocationRepository.cacheDirectory(context, StorageFolderKind.SONG_CACHE)
        }

        fun safTreeUriToFile(uriString: String?): File? {
            if (uriString.isNullOrBlank()) return null
            if (uriString.startsWith("/")) return File(uriString)
            val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
            if (uri.scheme == "file") return uri.path?.let(::File)
            val rawPath = uri.path ?: return null
            // Expected SAF tree path: /tree/primary:Download/Music_LL or /tree/XXXX-XXXX:Music
            val treePart =
                rawPath
                    .substringAfter("/tree/", "")
                    .substringBefore("/document/")
                    .takeIf { it.isNotBlank() }
                    ?: return null
            val decoded = Uri.decode(treePart)
            val colonIdx = decoded.indexOf(':')
            if (colonIdx <= 0) return null
            val volume = decoded.substring(0, colonIdx)
            val relPath = decoded.substring(colonIdx + 1).trimStart('/')
            val baseDir =
                if (volume.equals("primary", ignoreCase = true)) {
                    Environment.getExternalStorageDirectory()
                } else {
                    File("/storage/$volume")
                }
            return if (relPath.isBlank()) baseDir else File(baseDir, relPath)
        }

        internal fun detectAudioExtension(
            file: File,
            cacheKey: String,
        ): String {
            val header = ByteArray(12)
            val read =
                runCatching {
                    FileInputStream(file).use { it.read(header) }
                }.getOrDefault(0)
            if (read >= 4) {
                if (header[0] == 'f'.code.toByte() &&
                    header[1] == 'L'.code.toByte() &&
                    header[2] == 'a'.code.toByte() &&
                    header[3] == 'C'.code.toByte()
                ) {
                    return "flac"
                }
                if (header[0] == 'O'.code.toByte() &&
                    header[1] == 'g'.code.toByte() &&
                    header[2] == 'g'.code.toByte() &&
                    header[3] == 'S'.code.toByte()
                ) {
                    return "ogg"
                }
                if (header[0] == 0x1A.toByte() &&
                    header[1] == 0x45.toByte() &&
                    header[2] == 0xDF.toByte() &&
                    header[3] == 0xA3.toByte()
                ) {
                    return "opus"
                }
                if (read >= 8 &&
                    header[4] == 'f'.code.toByte() &&
                    header[5] == 't'.code.toByte() &&
                    header[6] == 'y'.code.toByte() &&
                    header[7] == 'p'.code.toByte()
                ) {
                    return "m4a"
                }
                if ((header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) ||
                    (header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0)
                ) {
                    return "mp3"
                }
            }
            return if (cacheKey.contains("flac", ignoreCase = true)) "flac" else "m4a"
        }

        private fun mimeTypeForExtension(ext: String): String =
            when (ext.lowercase()) {
                "flac" -> "audio/flac"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "ogg" -> "audio/ogg"
                "opus", "webm" -> "audio/webm"
                else -> "audio/*"
            }

        private fun ensureWritable(dir: File): Boolean =
            runCatching {
                if (dir.exists() && !dir.isDirectory) return@runCatching false
                if (!dir.exists() && !dir.mkdirs()) return@runCatching false
                val probe = File(dir, ".yuma_write_probe")
                probe.writeText("ok")
                probe.delete()
            }.getOrDefault(false)

        private fun moveFile(
            source: File,
            target: File,
        ): Boolean {
            if (target.exists() && target != source) {
                runCatching { target.delete() }
            }
            target.parentFile?.mkdirs()
            if (source.renameTo(target)) return true
            return runCatching {
                FileInputStream(source).use { input ->
                    FileOutputStream(target).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                source.delete()
                true
            }.getOrDefault(false)
        }
    }
}
