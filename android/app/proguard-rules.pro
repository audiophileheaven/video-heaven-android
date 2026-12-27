# SPDX-License-Identifier: GPL-3.0-or-later
# Crash reports stay readable: line numbers kept.
-keepattributes SourceFile,LineNumberTable
# Our JNI bridge is called by name.
-keep class com.audiophileheaven.video.core.mpv.** { *; }
-keep class com.audiophileheaven.video.core.comb.Reader { *; }
