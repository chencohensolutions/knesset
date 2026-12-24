package com.chencohensolutions.knesset.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chencohensolutions.knesset.data.video.VideoLookup
import com.chencohensolutions.knesset.resources.*
import com.chencohensolutions.knesset.ui.VideoPlayerRoute
import com.chencohensolutions.knesset.ui.components.ItemRow
import com.chencohensolutions.knesset.ui.theme.AppTheme
import com.chencohensolutions.knesset.ui.theme.Space
import com.chencohensolutions.knesset.ui.video.DownloadIconButton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import org.jetbrains.compose.resources.stringResource

/** Runs a lookup while its section is on screen and keeps the result, so scrolling away and back does not restart it. */
class VideoLookupState(private val source: Flow<VideoLookup>) {
    private val _value = MutableStateFlow(VideoLookup())
    val value: StateFlow<VideoLookup> = _value.asStateFlow()

    suspend fun run() {
        if (_value.value.done) return
        source.catch { emit(_value.value.copy(done = true)) }.collect { next ->
            // A restarted lookup begins empty; keep what was already shown until it catches up.
            if (next.done || next.refs.size >= _value.value.refs.size) _value.value = next
        }
    }
}

@Composable
internal fun VideosBody(section: Section.Videos, title: String?) {
    val lookup = section.lookup ?: return
    val state by lookup.value.collectAsStateWithLifecycle()
    LaunchedEffect(lookup) { lookup.run() }
    SectionHeader(title, state.refs.size, null)
    Column(Modifier.padding(horizontal = Space.xs)) {
        val single = state.refs.size == 1 && state.done
        state.refs.forEach { v ->
            if (v.isStream) {
                ItemRow(
                    if (single) stringResource(Res.string.watch) else v.title, v.source,
                    route = VideoPlayerRoute(v.url, if (single) section.playerTitle else v.title, section.fallbackPage),
                    trailing = { DownloadIconButton(v.url, if (single) section.playerTitle else v.title) },
                )
            } else ItemRow(stringResource(Res.string.open_in_browser), v.source, url = v.url)
        }
    }
    if (!state.done) {
        Row(Modifier.padding(horizontal = Space.l, vertical = Space.s), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text(stringResource(Res.string.video_checking), style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textSecondary)
        }
    } else if (state.refs.isEmpty()) {
        Text(stringResource(Res.string.no_video), Modifier.padding(horizontal = Space.l, vertical = Space.s), style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textSecondary)
    }
}
