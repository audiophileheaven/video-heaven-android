// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.audiophileheaven.video.core.droid.SoundLoop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where the sound goes now. Android chooses; the sound's delay is remembered for each (a Bluetooth headset is late by its own amount). */
data class Output(val key: String, /** The device's own name, or a [Said] of ours. */ val called: Any, val wireless: Boolean = false) {
    val name get() = called.toString()
}

class Outputs(context: Context) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    /** Our own USB driver has this DAC. */
    var own: Output? = null
        set(v) {
            field = v
            again()
        }
    /** Test builds: something is plugged in that no emulator has. */
    var pretend: Output? = null
        set(v) {
            field = if (com.audiophileheaven.video.BuildConfig.DEBUG) v else null
            again()
        }
    private val _now = MutableStateFlow(read())
    val now: StateFlow<Output> = _now

    init {
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = again()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = again()
        }, Handler(Looper.getMainLooper()))
    }

    fun again() {
        _now.value = read()
    }

    /** Android itself has a USB sound card now. */
    fun usb() = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { kind(it.type) == 1 }

    private fun read(): Output {
        own?.let { return it }
        pretend?.let { return it }
        val all = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        // Android's own answer where it gives one; before that, the usual order of preference
        val asked = if (Build.VERSION.SDK_INT >= 33) runCatching { am.getAudioDevicesForAttributes(SoundLoop.ATTRIBUTES).firstOrNull() }.getOrNull() else null
        val d = asked ?: all.minByOrNull { rank(it.type) } ?: return Output("phone", Said(R.string.output_phone))
        val name = d.productName?.toString().orEmpty()
        return when (kind(d.type)) {
            0 -> Output("bt:$name", name.ifEmpty { "Bluetooth" }, wireless = true)
            1 -> Output("usb:$name", name.removePrefix("USB-Audio - ").ifEmpty { "USB" })
            2 -> Output("wired", Said(R.string.output_wired))
            3 -> Output("tv:$name", Said(R.string.output_tv))
            4 -> Output("other:${d.type}", Said(R.string.output_other))
            else -> Output("phone", Said(R.string.output_speaker))
        }
    }

    private fun kind(t: Int) = when (t) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID, 26 /* BLE headset */, 27 /* BLE speaker */, 30 /* BLE broadcast */ -> 0
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 1
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG -> 2
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, 29 /* eARC */ -> 3
        // (a dock, a wireless screen, a digital line: not the phone's own, so what it says of its volume is not taken for granted)
        AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_REMOTE_SUBMIX, 31 /* analog dock */ -> 4
        else -> 9
    }

    /** Without Android's own answer: these are often there and not used, so the phone's speaker goes before them. */
    private fun rank(t: Int) = kind(t).let { if (it == 4) 10 else it }
}
