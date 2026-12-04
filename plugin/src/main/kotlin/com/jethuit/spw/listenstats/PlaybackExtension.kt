package com.jethuit.spw.listenstats

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

@Extension
class PlaybackExtension : PlaybackExtensionPoint {
    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        PluginSession.current?.playback?.onStateChanged(state)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        PluginSession.current?.playback?.onIsPlayingChanged(isPlaying)
    }

    override fun onSeekTo(position: Long) {
        PluginSession.current?.playback?.onSeekTo(position)
    }

    override fun onPositionUpdated(position: Long) {
        PluginSession.current?.playback?.onPositionUpdated(position)
    }

    // The host can prefetch lyrics before switching tracks.
    override fun onBeforeLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? = null
}
