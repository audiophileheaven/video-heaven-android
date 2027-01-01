// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core

import android.net.Uri
import android.view.Surface
import com.audiophileheaven.video.core.comb.Plan
import com.audiophileheaven.video.subs.Cue
import kotlinx.coroutines.flow.StateFlow

/** What is opened: a file by its address, with its name and (when Android tells it) its path. */
data class Source(val uri: Uri, val name: String, val path: String? = null, val size: Long = 0) {
    /** What the player remembers a file by: its path, else its address. */
    val key: String get() = path ?: uri.toString()
}

enum class TrackKind { VIDEO, AUDIO, SUBTITLE }

data class Track(
    val id: Int,
    val kind: TrackKind,
    val codec: String,
    val lang: String = "",
    val title: String = "",
    val selected: Boolean = false,
    /** From a file beside the video, and that file's name. */
    val file: String? = null,
    val default: Boolean = false,
    val forced: Boolean = false,
    /** False when this phone has no decoder for it. */
    val playable: Boolean = true,
    /** The language as the file writes it ("ger", "de"); [lang] is its English name, by which a choice is remembered. */
    val code: String = "",
)

data class Chapter(val startMs: Long, val title: String)

enum class Hdr { NONE, PQ, HLG }

data class VideoInfo(
    val codec: String,
    /** The picture as it is stored, before turning. */
    val width: Int,
    val height: Int,
    /** Width over height as it is seen: turned, with its pixels' own shape. */
    val aspect: Float,
    val fps: Float,
    val hdr: Hdr,
    val decoder: String,
    val hardware: Boolean,
    /** Why this decoder, when the first choice failed. */
    val note: Said? = null,
    /** Made of fields, and the decoder leaves their comb lines in the picture: whoever draws takes them out. */
    val combed: Boolean = false,
    /** Pictures shown for each frame of the file: two when television's halves are taken apart. */
    val pictures: Float = 1f,
    /** Made for Dolby Vision alone, in this profile (5, or 10 without an ordinary picture): its colours mean something only together with the numbers that come with each picture. 0: any other film. */
    val dolby: Int = 0,
    /** It is one of those, and what is on the screen was made without its numbers: the colours are wrong. */
    val wrongColours: Boolean = false,
) {
    /** Pictures a second as they are shown. */
    val rate get() = fps * pictures
}

data class AudioInfo(val codec: String, val rate: Int, val channels: Int, val decoder: String, val format: String)

enum class Phase { IDLE, OPENING, READY, ENDED, FAILED }

data class CoreState(
    val phase: Phase = Phase.IDLE,
    /** The file this state speaks of ([Source.key]). */
    val key: String = "",
    val paused: Boolean = true,
    val seeking: Boolean = false,
    /** Playing was asked for and the picture or the sound is not there yet. */
    val waiting: Boolean = false,
    /** False for what another app hands over piece by piece: it plays, and there is no way to another place in it. */
    val seekable: Boolean = true,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val tracks: List<Track> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    val title: String = "",
    val video: VideoInfo? = null,
    val audio: AudioInfo? = null,
    /** Said to the viewer, in plain words. */
    val error: Said? = null,
    val soundNote: Said? = null,
    val shown: Long = 0,
    val dropped: Long = 0,
)

enum class SeekTo {
    EXACT,
    /** The keyframe at or before the place. */
    BACK,
    /** The first keyframe at or after it (exact when there is none left). */
    FORWARD,
    NEAREST,
}

/**
 * The one way the app speaks to whatever plays: Android's own decoders ([droid.DroidCore]) or libmpv. Every call returns
 * at once and may come from the main thread; what happened shows in [state].
 */
interface VideoCore {
    /** "Android" or "mpv", for the information card. */
    val name: String
    val state: StateFlow<CoreState>
    /** True when the core draws subtitles into the picture itself (mpv, libass). */
    val drawsSubtitles: Boolean

    /** [sound]: asked once the file's sound tracks are known, before the first of it is heard; null: the file's own choice. */
    fun load(source: Source, startMs: Long, play: Boolean, sound: (List<Track>) -> Track? = { null })
    fun stop()
    fun release()

    fun setPaused(paused: Boolean)
    fun seek(ms: Long, how: SeekTo)
    /** Where the picture is now; while a seek runs, where it goes. */
    fun positionMs(): Long
    fun setSpeed(speed: Float)
    /** Can its sound go to our own USB driver ([com.audiophileheaven.video.play.OwnDriver])? */
    val takesOwnSound: Boolean get() = false
    /** From now on the sound goes there; what the driver does not take goes to Android. False: to Android again. */
    fun soundToOwn(on: Boolean) = Unit

    /** 0..1, on top of the phone's own volume. */
    fun setGain(gain: Float)
    /** The sound later (+) or earlier (−) against the picture. */
    fun setSoundDelay(ms: Int)
    /** The pictures are wanted so many seconds of the film before the sound that belongs to them: whoever draws holds them as long. */
    fun setLead(seconds: Double) = Unit
    /** The same for the words; a core that only lists its [cues] leaves this to whoever asks for them. */
    fun setSubtitleDelay(ms: Int) = Unit
    /** The subtitles at the foot that the core draws itself, higher by this part of the picture's height. */
    fun liftSubtitles(part: Float) = Unit
    /** 1 is usual. For the subtitles the core draws itself. */
    fun setSubtitleSize(scale: Float) = Unit

    /** Play [from]..[to] again and again (-1, -1: no more). False when the core leaves the jumping back to whoever asks. */
    fun setPart(from: Long, to: Long): Boolean = false

    /** Draw with less effort from now on, because pictures get lost; false when there is nothing left to save. */
    fun easier(): Boolean = false
    /** With all effort again: another film may be light. */
    fun fully() = Unit

    /** What this core can do for the picture with this phone's graphics. */
    val clarities: Set<Clarity> get() = setOf(Clarity.ORIGINAL)
    fun setClarity(look: Clarity) = Unit
    /** Any thread: [clarities] has become less, the graphics did not take it. */
    var onClarities: (() -> Unit)?
        get() = null
        set(_) = Unit

    /** What has to be done to the pictures of the file [key] because each frame holds two moments; null: nobody knows yet. Before it is loaded, or while it plays. */
    fun setComb(key: String, plan: Plan?) = Unit

    fun selectSound(id: Int)
    /** Null: off. */
    fun selectSubtitles(id: Int?)
    fun addSubtitles(source: Source, select: Boolean)
    /** The lines to show at a time in the file (cores that do not draw them). */
    fun cues(ms: Long): List<Cue>
    /** Goes up whenever [cues] may answer differently for the same time. */
    val cuesVersion: StateFlow<Int>

    /** False: only the sound goes on (the app is in the background), the picture's decoder rests. */
    fun setPicture(on: Boolean)
    /** Called from the core's own thread once no frame of the file before can come any more. */
    var onEmpty: (() -> Unit)?
    /** Where the picture goes. Null while there is nowhere to draw. */
    fun setOutput(surface: Surface?)
}
