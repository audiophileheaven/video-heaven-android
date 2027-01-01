// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.util.Log
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.play.Order
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One video in the library. */
data class Video(
    val source: Source,
    val title: String,
    /** The folder it is in, as shown: "Movies/Concerts". */
    val folder: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val modified: Long,
) {
    val key get() = source.key
    val quality get() = Names.quality(width, height)
}

data class Folder(val path: String, val videos: List<Video>) {
    val bytes = videos.sumOf { it.source.size }
    val lengthMs = videos.sumOf { it.durationMs }
}

enum class Access { NONE, SOME, ALL }

/** The videos on this phone: Android's own media index in one question, and the folders added by hand. */
class Library(private val context: Context, private val scope: CoroutineScope, private val trees: () -> Set<String>) {
    private val _folders = MutableStateFlow<List<Folder>?>(null)
    /** In path order; null until the first look is done. */
    val folders: StateFlow<List<Folder>?> = _folders
    /** Subtitle files the app may read, by their folder's real path. */
    @Volatile private var subtitles: Map<String, List<Source>> = emptyMap()
    private var job: Job? = null
    private var watching = false

    fun access(): Access {
        fun has(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 && has(Manifest.permission.READ_MEDIA_VIDEO) -> Access.ALL
            Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SOME
            Build.VERSION.SDK_INT < 33 && has(Manifest.permission.READ_EXTERNAL_STORAGE) -> Access.ALL
            else -> Access.NONE
        }
    }

    fun video(key: String): Video? = _folders.value?.firstNotNullOfOrNull { f -> f.videos.firstOrNull { it.key == key } }

    /** Looks again, soon; many calls make one look. */
    fun refresh(after: Long = 0) {
        watch()
        job?.cancel()
        job = scope.launch {
            delay(after)
            val found = withContext(Dispatchers.IO) { runCatching { look() }.onFailure { Log.w("ahv-lib", "library", it) }.getOrNull() }
            if (found != null) _folders.value = found
            else if (_folders.value == null) _folders.value = emptyList()
        }
    }

    private fun watch() {
        if (watching) return
        watching = true
        runCatching {
            context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(self: Boolean) = refresh(700)
            })
        }
    }

    private fun look(): List<Folder> {
        val videos = LinkedHashMap<String, Video>()
        if (access() != Access.NONE) index(videos)
        if (Build.VERSION.SDK_INT == 29 && access() == Access.ALL) disk(videos)
        val subs = HashMap<String, ArrayList<Source>>()
        for (t in trees()) runCatching { tree(Uri.parse(t), videos, subs) }.onFailure { Log.w("ahv-lib", "folder: ${it.message}") }
        subtitles = subs
        return videos.values.groupBy { it.folder }
            .map { (p, v) -> Folder(p, v.sortedWith { a, b -> Names.natural(a.source.name, b.source.name) }) }
            .sortedWith { a, b -> Names.naturalPath(Places.shown(a.path), Places.shown(b.path)) }
    }

    private val volumes: Map<String, String> by lazy {
        val sm = context.getSystemService(StorageManager::class.java)
        val cards = sm.storageVolumes.filter { !it.isPrimary }
        cards.associate { v -> (v.uuid ?: "").lowercase() to (if (cards.size == 1 && v.isRemovable) Places.CARD else v.getDescription(context) ?: Places.CARD_UNNAMED) }
    }

    /** "/storage/emulated/0/Movies/x" is shown as "Movies/x", a card's as "SD card/x" (with [Places]' signs for our words). */
    fun shown(folder: String): String {
        val p = folder.trimEnd('/')
        val own = Regex("^/storage/emulated/\\d+(/|$)").find(p)
        if (own != null) return p.substring(own.range.last + 1).ifEmpty { Places.PHONE }
        val card = Regex("^/storage/([^/]+)(/|$)").find(p) ?: return p.ifEmpty { Places.VIDEOS }
        val name = volumes[card.groupValues[1].lowercase()] ?: Places.CARD
        val rest = p.substring(card.range.last + 1)
        return if (rest.isEmpty()) name else "$name/$rest"
    }

    @Suppress("DEPRECATION") // (DATA is the only column with the real path; it is only shown and remembered)
    private fun index(into: MutableMap<String, Video>) {
        val m = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val cols = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATA, MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.DATE_MODIFIED,
        )
        context.contentResolver.query(m, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val path = c.getString(2)
                val name = c.getString(1) ?: path?.substringAfterLast('/') ?: continue
                val uri = ContentUris.withAppendedId(m, id)
                val v = Video(
                    Source(uri, name, path, c.getLong(3)), Names.display(name), shown(path?.substringBeforeLast('/', "").orEmpty()),
                    c.getLong(4), c.getInt(5), c.getInt(6), c.getLong(7),
                )
                into[v.key] = v
            }
        }
    }

    /**
     * Android 10 leaves files out of its index that its own decoders cannot read (old .avi, .wmv, .flv); there an app may still
     * look for itself. (Newer versions list every video by its name.)
     */
    private fun disk(into: MutableMap<String, Video>) {
        val sm = context.getSystemService(StorageManager::class.java)
        val tops = sm.storageVolumes.mapNotNull { v -> if (v.isPrimary) "/storage/emulated/0" else v.uuid?.let { "/storage/$it" } }
        val left = ArrayDeque(tops.map { File(it) to 0 })
        var seen = 0
        while (left.isNotEmpty() && seen++ < 5_000) {
            val (dir, deep) = left.removeLast()
            val files = dir.listFiles() ?: continue
            if (files.any { it.name == ".nomedia" }) continue
            for (f in files) {
                if (f.name.startsWith(".") || deep == 0 && f.name == "Android") continue
                if (f.isDirectory) {
                    if (deep < 8) left.add(f to deep + 1)
                } else if (Names.isVideo(f.name)) {
                    val s = Source(Uri.fromFile(f), f.name, f.path, f.length())
                    if (s.key !in into && f.length() > 0) into[s.key] = Video(s, Names.display(f.name), shown(dir.path), 0, 0, 0, f.lastModified() / 1000)
                }
            }
        }
    }

    /** The real path behind a document id ("primary:Movies/x"), when it has one. */
    private fun real(id: String): String? {
        val v = id.substringBefore(':', "")
        val rest = id.substringAfter(':', "")
        return when {
            v == "primary" -> "/storage/emulated/0/$rest"
            Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}").matches(v) -> "/storage/$v/$rest"
            else -> null
        }?.trimEnd('/')
    }

    /** The real path behind an address another app sent, when it can be known: then the file is found in the library. */
    fun pathOf(u: Uri): String? {
        if (u.scheme == "file") return u.path
        if (u.scheme != "content") return null
        fun data(q: Uri): String? = runCatching {
            @Suppress("DEPRECATION")
            context.contentResolver.query(q, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.startsWith("/") }
        return runCatching {
            when (u.authority) {
                "com.android.externalstorage.documents" -> real(DocumentsContract.getDocumentId(u))
                "com.android.providers.media.documents" -> DocumentsContract.getDocumentId(u).takeIf { it.startsWith("video:") }?.substringAfter(':')?.toLongOrNull()
                    ?.let { data(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, it)) }
                else -> data(u)
            }
        }.getOrNull()
    }

    private fun tree(tree: Uri, into: MutableMap<String, Video>, subs: MutableMap<String, ArrayList<Source>>) {
        val top = DocumentsContract.getTreeDocumentId(tree)
        val stack = ArrayDeque(listOf(top to (real(top) ?: top.substringAfter(':').ifEmpty { Places.FOLDER })))
        val seen = HashSet<String>()
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        while (stack.isNotEmpty() && seen.size < 20_000) {
            val (dir, path) = stack.removeLast()
            if (!seen.add(dir)) continue
            runCatching {
                context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir), cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2).orEmpty()
                        if (mime == Document.MIME_TYPE_DIR) {
                            if (!name.startsWith(".")) stack.add(id to "$path/$name")
                            continue
                        }
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        if (Names.isSubtitle(name)) subs.getOrPut(path) { ArrayList() }.add(Source(uri, name, null, c.getLong(3)))
                        if (!mime.startsWith("video/") && !Names.isVideo(name)) continue
                        val file = real(id)
                        val s = Source(uri, name, file, c.getLong(3))
                        if (s.key !in into) into[s.key] = Video(s, Names.display(name), shown(path), 0, 0, 0, c.getLong(4) / 1000)
                    }
                }
            }.onFailure { Log.w("ahv-lib", "a folder could not be read: ${it.message}") }
        }
    }

    /**
     * Subtitle files that belong to a video: in its folder, their name beginning with the video's. From the folders added by
     * hand; on Android 10 also straight from the disk (newer versions show an app only media files there).
     */
    fun subtitlesFor(source: Source): List<Source> {
        val path = source.path ?: return emptyList()
        val dir = path.substringBeforeLast('/')
        val stem = Names.stem(path.substringAfterLast('/'))
        val near = (subtitles[dir].orEmpty() + listOf("Subs", "Subtitles", "subs", "subtitles").flatMap { subtitles["$dir/$it"].orEmpty() }).toMutableList()
        runCatching {
            File(dir).listFiles { f -> Names.isSubtitle(f.name) && f.canRead() }?.forEach { f ->
                if (near.none { it.name == f.name }) near.add(Source(Uri.fromFile(f), f.name, f.path, f.length()))
            }
        }
        return near.filter { it.name.startsWith(stem, true) }.sortedWith { a, b -> Names.natural(a.name, b.name) }
    }

    fun sorted(videos: List<Video>, by: Order): List<Video> = when (by) {
        Order.NAME -> videos
        Order.NEWEST -> videos.sortedByDescending { it.modified }
        Order.OLDEST -> videos.sortedBy { it.modified }
        Order.LENGTH -> videos.sortedByDescending { it.durationMs }
        Order.SIZE -> videos.sortedByDescending { it.source.size }
    }

    /** The folders in the same order, by the first video each now has: "Newest" puts what came last at the top of the page. */
    fun foldersSorted(folders: List<Folder>, by: Order): List<Folder> {
        if (by == Order.NAME) return folders
        val place = sorted(folders.map { it.videos.first() }, by).withIndex().associate { it.value.key to it.index }
        return folders.sortedBy { place[it.videos.first().key] }
    }
}
