// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

/** Our own USB driver behind mpv's output "heaven": `native/jni/ahv_usb.c`, `native/usb`. Any thread; [load] first. */
class OwnSound {
    external fun load(): Boolean
    /** A DAC is about to be taken: mpv may open its output already and waits for it. */
    external fun expect(on: Boolean)
    /**
     * Null: the DAC is ours. Else why not. [level], 0 to 1: never louder than [gentle] in the first moment, then rising to it;
     * lower by as much as the DAC's own volume stands higher now than [stood], in dB, when the level was chosen (NaN: not known).
     */
    external fun attach(fd: Int, name: ByteArray, level: Double, gentle: Double, stood: Double): ByteArray?
    external fun giveBack()
    /** Never waits for the DAC. */
    external fun level(to: Double)
    /** Looks where the DAC's own volume stands. Speaks to the DAC: never on the main thread. */
    external fun watch()
    /** One step of the DAC's own volume, which stays there; where it stands then, in dB. Speaks to the DAC. */
    external fun ownStep(up: Boolean): Double
    /** `key=value` pairs with tabs between them. */
    external fun told(): ByteArray?
    external fun log(): ByteArray?
    /** The interfaces the driver needs, by their numbers. */
    external fun interfaces(raw: ByteArray, configuration: Int): ByteArray?
    /** Emulator tests only: a simulated DAC whose own volume stands at [own] dB. */
    external fun pretend(big: Int, own: Double, level: Double, gentle: Double, stood: Double): ByteArray?
    /** Emulator tests only: null pulls the plug, "fail" spoils the wire, a path writes down what the DAC received. */
    external fun pretendDo(path: ByteArray?): Int
}
