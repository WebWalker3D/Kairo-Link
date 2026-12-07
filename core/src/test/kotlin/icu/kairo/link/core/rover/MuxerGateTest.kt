package icu.kairo.link.core.rover

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuxerGateTest {
    @Test fun waits_for_video() = assertFalse(MuxerGate.ready(videoTrack = -1, audioTrack = 1, wantAudio = true, audioFailed = false))

    @Test fun waits_for_audio_when_wanted() = assertFalse(MuxerGate.ready(videoTrack = 0, audioTrack = -1, wantAudio = true, audioFailed = false))

    @Test fun starts_with_both_tracks() = assertTrue(MuxerGate.ready(videoTrack = 0, audioTrack = 1, wantAudio = true, audioFailed = false))

    @Test fun video_only_when_no_audio_requested() = assertTrue(MuxerGate.ready(videoTrack = 0, audioTrack = -1, wantAudio = false, audioFailed = false))

    @Test fun video_only_once_audio_failed() = assertTrue(MuxerGate.ready(videoTrack = 0, audioTrack = -1, wantAudio = true, audioFailed = true))
}
