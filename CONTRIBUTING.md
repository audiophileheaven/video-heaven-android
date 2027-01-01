# Taking Part

Thank you for looking. The most useful thing right now is to hear how the app behaves on your phone: smooth motion above all, an old television recording, or an HDR film. An [issue](https://github.com/audiophileheaven/video-heaven-android/issues/new/choose) with that is a contribution.

## Better Words In Your Language

The app's words lie in `android/app/src/main/res/values…/strings.xml`, one file for each language; above each text in the English file (`values`) stands a note that says what it is and where. If something sounds odd, an [issue](https://github.com/audiophileheaven/video-heaven-android/issues/new/choose) with the sentence and how you would say it is all we need. Whoever wants to do more: `tools/texts.py` prints the texts with their notes and checks a changed file. Texts whose note begins with [loudness] deserve special care: a wrong word there could make somebody turn the sound up.

## Changes To The Code

1. For anything larger than a small fix, open an issue first, so that no work is wasted.
2. Keep a change to one thing, and say in a sentence or two what was wrong and how you know it is right now.
3. Run `gradle -p android :app:testDebugUnitTest`. If the change can be seen, add a picture before and after.
4. Sign your commits off: `git commit -s`. It adds a line with your name and address, by which you say that you wrote the change or may pass it on, as the [Developer Certificate of Origin](https://developercertificate.org) puts it. Your work stays yours, under the licence of the file you changed.

Some habits of this code:

- **The film comes first.** What the interface wants to draw waits for the next free moment, and what is too much for a phone steps down one thing at a time, with one sentence on the screen.
- What moves on the screen starts from rest and settles without a jolt (`ui/Motion.kt`). Nothing pops.
- A paused film costs nothing: no picture is drawn while nothing changes.
- **Nothing may ever get louder by itself.** A change near the volume (`play/Level.kt`, `play/Loud.kt`, `native/usb`, `native/engine`) needs a test that fails without it.
- The app has no permission to use the internet, and will not get one.

This page shows released versions. We work on the next one elsewhere, so a change of yours goes into it by hand and comes back here with the next release, with your name in the notes.

## With Each Other

Be friendly, speak about the work and not about the person, and assume the other means well. Anyone who cannot will be asked once, and then blocked. Trouble with somebody here: audiophileheavenreviews@gmail.com.
