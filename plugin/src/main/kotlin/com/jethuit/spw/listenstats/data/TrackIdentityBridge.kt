package com.jethuit.spw.listenstats.data

import kotlin.math.abs

/** Resolves a historical track for one statistics read without changing its saved identity. */
internal class TrackIdentityBridge(
    private val index: TrackFingerprintIndex.Snapshot,
    private val localLibrary: String,
    private val trackVisible: (TrackMeta) -> Boolean
) {
    private data class Evidence(val path: String, val durationMs: Long, val fingerprint: String?)
    private data class Resolution(val track: TrackMeta?)

    private val resolutions = HashMap<Evidence, Resolution>()
    val fileEvidence = TrackFingerprintIndex.FileEvidence()

    fun isVisible(track: TrackMeta): Boolean = trackVisible(track)

    fun resolve(library: String, track: TrackMeta, recordedFingerprint: String?): TrackMeta? {
        if (library == localLibrary && track.id in index.catalogIds) return null
        if (recordedFingerprint == null && track.path.isBlank()) return null
        val evidence = Evidence(track.path, track.durationMs, recordedFingerprint)
        return resolutions.getOrPut(evidence) {
            val hash = recordedFingerprint ?: index.fingerprintByRetainedPath(track, fileEvidence)
            val match = hash?.let { index.candidates(it).singleOrNull() }?.takeIf { candidate ->
                val duration = candidate.durationMs
                (track.durationMs <= 0 || duration <= 0 || abs(track.durationMs - duration) <= 2_000L) &&
                    trackVisible(candidate) && index.fingerprint(candidate, fileEvidence) == hash
            }
            Resolution(match)
        }.track
    }
}
