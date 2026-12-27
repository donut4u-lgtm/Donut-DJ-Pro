# Donut DJ Pro

Donut DJ Pro is an Android dual-deck DJ mixing app. The project is under active development; a successful CI build confirms compilation, not real-device audio behavior.

## Implemented in the current source

- Dual ExoPlayer decks with local music-library browsing and document-picker loading.
- Dual jog wheels with a decoded-PCM scratch path and a seek/scrub fallback when PCM scratch playback is unavailable.
- Waveform decoding, seeking, live playhead, estimated beat markers and live estimated beat-phase display.
- Per-deck BPM estimation, tap tempo, manual BPM editing and fine adjustment.
- Approximate beat sync with selectable master deck, manual beat-grid offset and manual calibration at the playhead.
- Beat jumps, quantized beat loops, loop roll, saved loop recall, main cue and eight per-track hot cues.
- Pitch adjustment, pitch range selection, pitch reset and key-lock option.
- Mixer with channel gain, master level, crossfader and selectable crossfade curve.
- Three-band EQ, EQ kill, EQ-based filter sweep, bass boost, reverb, stereo widening, echo and flanger processing paths.
- Eight sampler pads with saved audio selections and sampler master level.
- Mix recording through Android playback capture with WAV export to the device's Music/Donut DJ Pro folder.
- Saved mixer, deck performance, cue, loop, sampler and effect settings.

## Important limitations — not yet verified as professional-grade

- BPM detection and beat-grid phase are estimates. They are not a full transient/downbeat analysis system; manual calibration may be needed.
- Beat Sync is approximate and depends on the BPM and beat-grid estimates.
- The filter sweep is EQ-based attenuation, not a dedicated resonant DJ low/high-pass filter.
- Android audio-effect availability and behavior vary by device. Echo/flanger and other effects need listening tests on target phones.
- Scratch quality, latency, pitch/key-lock quality, simultaneous deck playback, sampler timing and recording output require physical-device testing.
- Android playback capture can be restricted by device/OS policy or audio routing. A successful build does not prove that the exported WAV contains the intended mix.
- No claim is made that every professional feature of commercial DJ software is present.

## Build and test

GitHub Actions builds the Android APK from the main branch. A green workflow means the configured build job passed. It does not replace installation and functional testing on a real Android phone.

Before calling the app release-ready, test at minimum:

1. Load and play two different local tracks simultaneously.
2. Scratch each deck in both directions; check that playback resumes at the scratch position.
3. Adjust pitch, BPM, sync master and beat-grid calibration; confirm settings remain correct after changing tracks and restarting.
4. Test cue points, hot cues, beat jumps, loops, loop roll and saved loop recall.
5. Listen to EQ, filter sweep, bass boost, reverb, echo and flanger on both normal playback and scratch playback.
6. Test sampler pads while both decks are playing.
7. Record a mix, stop/export it, and play the exported WAV in another player.
8. Check portrait/landscape layout, touch targets, performance, heat and audio dropouts on the target phone.

## Project details

- Package: com.donut4u.djpro
- Minimum SDK: 24
- Compile/target SDK: 35
- Main screen: app/src/main/java/com/donut4u/djpro/MainActivity.kt
- Audio components: ScratchAudioDeck.kt, DeckFxAudioProcessor.kt, AudioWaveformDecoder.kt, MixRecordingService.kt
