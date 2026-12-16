package io.github.kid141252010.lyric

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * [position] returns the current playback time in milliseconds. Pass the same [lyrics] instance
 * across recompositions. Change [seekId] for external seeks and repeats, not normal clock ticks.
 * [onSeek] receives a line's start time in milliseconds. Omit it for a read-only surface.
 */
@Composable
fun FantasticLyrics(
    lyrics: LyricSong?,
    position: () -> Long,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    style: LyricsStyle = LyricsStyle(),
    seekId: Long = 0L,
    onSeek: ((Long) -> Unit)? = null,
) {
    val binding = remember { PlaybackBinding() }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            binding.initialized = false
            FantasticLyricsView(context)
        },
        update = { view ->
            view.playbackPosition = position
            view.onSeek = onSeek
            view.setStyle(style)
            val replace = !binding.initialized || binding.song !== lyrics
            val jump = binding.seekId != seekId
            if (replace) view.setSong(lyrics)
            if (replace || jump || binding.playing != isPlaying) {
                view.sync(position(), isPlaying, discontinuity = jump)
                binding.song = lyrics
                binding.playing = isPlaying
                binding.seekId = seekId
                binding.initialized = true
            }
        },
    )
}

// Per-surface state, not Compose state: updates must never schedule more recompositions.
private class PlaybackBinding {
    var initialized = false
    var song: LyricSong? = null
    var playing = false
    var seekId = 0L
}
