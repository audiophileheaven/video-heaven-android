// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What the player remembers about a file. */
data class Memory(
    val key: String,
    val name: String = "",
    val uri: String = "",
    /** 0 when it was watched to the end or never started. */
    val position: Long = 0,
    val duration: Long = 0,
    val subDelay: Int = 0,
    /** The sound track chosen by hand, by its place among them; -1: the file's own choice. */
    val sound: Int = -1,
    /** The subtitles chosen by hand: a track's place, or -2 for off, -1 for the player's choice. */
    val subs: Int = -1,
    /** A subtitle file added by hand. */
    val subFile: String = "",
    val playedAt: Long = 0,
    /** What was chosen by hand about its comb lines (`play/Combs.kt`, one more than its number there), 0: nothing. */
    val comb: Int = 0,
    /** And which lines come first: 1 the upper ones, 0 the lower, -1: as found. */
    val combTop: Int = -1,
)

/** What a file's pictures said when they were looked at, and which file that was: its [size] and [date]. [all]: every place of it was looked at. */
data class Seen(val size: Long, val date: Long, val found: String, val all: Boolean)

/** What was chosen by hand last in a folder ([Habit]); empty: nothing yet. */
data class Habits(val sound: String = "", val subs: String = "")

/** The memory on disk (SQLite) with a copy in the hand; writes go out on their own thread. */
class Store(context: Context) {
    private val db = object : SQLiteOpenHelper(context, "memory.db", null, 3) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL(
                "CREATE TABLE file (key TEXT PRIMARY KEY, name TEXT NOT NULL, uri TEXT NOT NULL, position INTEGER NOT NULL, duration INTEGER NOT NULL, " +
                    "sub_delay INTEGER NOT NULL, sound INTEGER NOT NULL, subs INTEGER NOT NULL, sub_file TEXT NOT NULL, played_at INTEGER NOT NULL)"
            )
            d.execSQL("CREATE TABLE output_delay (output TEXT PRIMARY KEY, ms INTEGER NOT NULL)")
            onUpgrade(d, 1, 3)
        }

        override fun onUpgrade(d: SQLiteDatabase, from: Int, to: Int) {
            if (from < 2) d.execSQL("CREATE TABLE folder (path TEXT PRIMARY KEY, sound TEXT NOT NULL, subs TEXT NOT NULL)")
            if (from < 3) {
                d.execSQL("ALTER TABLE file ADD COLUMN comb INTEGER NOT NULL DEFAULT 0")
                d.execSQL("ALTER TABLE file ADD COLUMN comb_top INTEGER NOT NULL DEFAULT -1")
                d.execSQL("CREATE TABLE seen (key TEXT PRIMARY KEY, size INTEGER NOT NULL, date INTEGER NOT NULL, rule INTEGER NOT NULL, found TEXT NOT NULL, whole INTEGER NOT NULL, at INTEGER NOT NULL)")
            }
        }
        override fun onConfigure(d: SQLiteDatabase) {
            d.enableWriteAheadLogging()
        }
    }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "ahv-store") }
    private val all = HashMap<String, Memory>()
    private val delays = HashMap<String, Int>()
    private val habits = HashMap<String, Habits>()
    private val seen = HashMap<String, Seen>()
    private val _version = MutableStateFlow(0)
    /** Goes up at every change. */
    val version: StateFlow<Int> = _version

    /** Open once the disk has been read: before that, "nothing remembered" would be a guess, and writing it would make it true. */
    private val known = CountDownLatch(1)

    private fun whenRead() {
        if (known.count > 0) known.await(3, TimeUnit.SECONDS)
    }

    init {
        // (read before the first screen: some thousand short rows at most)
        io.execute {
            runCatching {
                db.readableDatabase.rawQuery("SELECT key, name, uri, position, duration, sub_delay, sound, subs, sub_file, played_at, comb, comb_top FROM file ORDER BY played_at DESC LIMIT 5000", null).use { c ->
                    synchronized(this) {
                        while (c.moveToNext()) {
                            val m = Memory(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getInt(5), c.getInt(6), c.getInt(7), c.getString(8), c.getLong(9), c.getInt(10), c.getInt(11))
                            all.putIfAbsent(m.key, m)
                        }
                    }
                }
                db.readableDatabase.rawQuery("SELECT output, ms FROM output_delay", null).use { c ->
                    synchronized(this) { while (c.moveToNext()) delays.putIfAbsent(c.getString(0), c.getInt(1)) }
                }
                db.readableDatabase.rawQuery("SELECT path, sound, subs FROM folder", null).use { c ->
                    synchronized(this) { while (c.moveToNext()) habits.putIfAbsent(c.getString(0), Habits(c.getString(1), c.getString(2))) }
                }
                db.readableDatabase.rawQuery("SELECT key, size, date, found, whole FROM seen WHERE rule = $RULE ORDER BY at DESC LIMIT 5000", null).use { c ->
                    synchronized(this) { while (c.moveToNext()) seen.putIfAbsent(c.getString(0), Seen(c.getLong(1), c.getLong(2), c.getString(3), c.getInt(4) != 0)) }
                }
            }
            known.countDown()
            _version.value++
        }
    }

    fun get(key: String): Memory? {
        whenRead()
        return synchronized(this) { all[key] }
    }

    fun update(key: String, change: (Memory) -> Memory) {
        whenRead()
        val now = synchronized(this) {
            val old = all[key] ?: Memory(key)
            val new = change(old)
            if (new == old) return
            all[key] = new
            new
        }
        _version.value++
        io.execute {
            runCatching {
                db.writableDatabase.replace("file", null, ContentValues().apply {
                    put("key", now.key); put("name", now.name); put("uri", now.uri); put("position", now.position); put("duration", now.duration)
                    put("sub_delay", now.subDelay); put("sound", now.sound); put("subs", now.subs); put("sub_file", now.subFile); put("played_at", now.playedAt)
                    put("comb", now.comb); put("comb_top", now.combTop)
                })
            }
        }
    }

    /** The newest first, of those that [ok] lets through. */
    @Synchronized fun recent(max: Int, ok: (Memory) -> Boolean): List<Memory> = all.values.filter { it.playedAt > 0 && ok(it) }.sortedByDescending { it.playedAt }.take(max)

    fun habits(folder: String): Habits {
        whenRead()
        return synchronized(this) { habits[folder] ?: Habits() }
    }

    fun setHabits(folder: String, change: (Habits) -> Habits) {
        val now = change(habits(folder))
        synchronized(this) { habits[folder] = now }
        io.execute { runCatching { db.writableDatabase.replace("folder", null, ContentValues().apply { put("path", folder); put("sound", now.sound); put("subs", now.subs) }) } }
    }

    /** What this file's pictures said; null: never looked at. */
    fun seen(key: String): Seen? {
        whenRead()
        return synchronized(this) { seen[key] }
    }

    /** Null: it is another file by now, what was known of it goes. */
    fun setSeen(key: String, now: Seen?) {
        synchronized(this) { if (now == null) seen.remove(key) else seen[key] = now }
        io.execute {
            runCatching {
                if (now == null) db.writableDatabase.delete("seen", "key = ?", arrayOf(key))
                else db.writableDatabase.replace("seen", null, ContentValues().apply {
                    put("key", key); put("size", now.size); put("date", now.date); put("rule", RULE); put("found", now.found); put("whole", if (now.all) 1 else 0); put("at", System.currentTimeMillis())
                })
            }
        }
    }

    /** Started and not finished, at least [length] long, newest first. */
    @Synchronized fun unfinished(max: Int, length: Long): List<Memory> = all.values.filter { it.position > 0 && it.duration >= length && it.playedAt > 0 }.sortedByDescending { it.playedAt }.take(max)

    fun forgetPositions() {
        synchronized(this) { all.replaceAll { _, m -> m.copy(position = 0) } }
        _version.value++
        io.execute { runCatching { db.writableDatabase.execSQL("UPDATE file SET position = 0") } }
    }

    fun outputDelay(output: String): Int {
        whenRead()
        return synchronized(this) { delays[output] ?: 0 }
    }

    fun setOutputDelay(output: String, ms: Int) {
        synchronized(this) { if (ms == 0) delays.remove(output) else delays[output] = ms }
        _version.value++
        io.execute {
            runCatching {
                if (ms == 0) db.writableDatabase.delete("output_delay", "output = ?", arrayOf(output))
                else db.writableDatabase.replace("output_delay", null, ContentValues().apply { put("output", output); put("ms", ms) })
            }
        }
    }

    private companion object {
        /** The rule that [seen] was found by (`RULE` in the desktop's comb.rs): another one looks again. */
        const val RULE = 2
    }
}
