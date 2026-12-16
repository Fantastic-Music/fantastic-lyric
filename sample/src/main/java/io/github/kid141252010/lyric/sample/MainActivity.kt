package io.github.kid141252010.lyric.sample

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kid141252010.lyric.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val song by produceState<LyricSong?>(null) {
                val xml = withContext(Dispatchers.IO) {
                    assets.open("tide.ttml").bufferedReader().use { it.readText() }
                }
                val parsed = LyricsParser.parse(xml, LyricsFormat.TTML, language = "en")
                parsed.prepareLayout()
                value = parsed
            }
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFABEEE6))) {
                song?.let { TidePlayer(it) }
            }
        }
    }
}

/** A silent, one-speed timeline. Only anchors change Compose state, never frame ticks. */
private class DemoClock(private val duration: Long) {
    private var anchor = 0L
    private var startedAt = SystemClock.uptimeMillis()
    var playing by mutableStateOf(true)
        private set
    var seekId by mutableLongStateOf(0L)
        private set
    var externalSeekId by mutableLongStateOf(0L)
        private set

    fun position(): Long = if (playing) minOf(duration, anchor + (SystemClock.uptimeMillis() - startedAt)) else anchor

    fun seek(time: Long, fromLyrics: Boolean = false) {
        anchor = time.coerceIn(0L, duration)
        startedAt = SystemClock.uptimeMillis()
        seekId++
        // Row taps already re-anchor the view. Only external seeks need a second signal.
        if (!fromLyrics) externalSeekId++
    }

    fun toggle() {
        anchor = position()
        if (!playing && anchor == duration) seek(0L)
        startedAt = SystemClock.uptimeMillis()
        playing = !playing
    }
}

@Composable
private fun TidePlayer(song: LyricSong) {
    val clock = remember(song) { DemoClock(song.duration) }
    var translated by remember { mutableStateOf(true) }
    LaunchedEffect(clock.playing, clock.seekId) {
        if (clock.playing) {
            delay(song.duration - clock.position())
            if (clock.playing && clock.position() == song.duration) clock.toggle()
        }
    }
    val sea = Brush.verticalGradient(listOf(Color(0xFF28596C), Color(0xFF142C49), Color(0xFF101D30)))
    Column(Modifier.fillMaxSize().background(sea).safeDrawingPadding()) {
        Column(Modifier.padding(start = 32.dp, top = 24.dp, bottom = 12.dp)) {
            Text("TTML  /  00:26  /  无声演示", color = MaterialTheme.colorScheme.primary,
                fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Text("潮汐信笺", color = Color.White, fontSize = 23.sp, letterSpacing = 3.sp)
        }
        FantasticLyrics(
            lyrics = song,
            position = clock::position,
            isPlaying = clock.playing,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            style = LyricsStyle(showTranslation = translated),
            seekId = clock.externalSeekId,
            onSeek = { clock.seek(it, fromLyrics = true) },
        )
        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { clock.seek(0L) }) { Text("回到开头") }
            Button(onClick = clock::toggle) { Text(if (clock.playing) "暂停" else "播放") }
            TextButton(onClick = { translated = !translated }) { Text(if (translated) "隐藏译文" else "显示译文") }
        }
    }
}
