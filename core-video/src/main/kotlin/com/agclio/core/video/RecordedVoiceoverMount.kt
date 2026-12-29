package com.agclio.core.video

/**
 * Reconcile against the active version before mutating, including after an unconfirmed response.
 * Rust upserts by stable asset/clip ID; its expectedVersion prevents overwriting a concurrent edit.
 */
internal suspend fun <Snapshot> mountRecordedVoiceover(
    planId: String,
    assetId: String,
    probe: MediaProbe,
    outStartMs: Long,
    read: suspend () -> Snapshot,
    plan: (Snapshot) -> EditPlan,
    register: suspend () -> Snapshot,
    patch: suspend (Int, AudioTrackClip) -> Snapshot,
): Snapshot {
    fun asset(snapshot: Snapshot): MediaAsset? {
        val current = plan(snapshot)
        check(current.planId == planId) { "剪辑工程已切换" }
        return current.assets.singleOrNull { it.assetId == assetId }?.also {
            check(it.kind == AssetKind.AUDIO && it.probe.contentUri == probe.contentUri &&
                it.probe.durationMs == probe.durationMs) { "录音素材身份不一致" }
        }
    }
    fun attached(snapshot: Snapshot): Boolean {
        val registered = asset(snapshot)
        val clip = plan(snapshot).audioTracks.singleOrNull { it.clipId == assetId } ?: return false
        check(registered != null && clip.assetId == assetId && clip.role == AudioTrackRole.VOICEOVER) {
            "录音轨道身份不一致"
        }
        return true
    }
    var snapshot = read()
    if (attached(snapshot)) return snapshot
    if (asset(snapshot) == null) snapshot = register()
    check(asset(snapshot) != null) { "录音素材未确认注册" }
    if (attached(snapshot)) return snapshot
    // Never repeat an unconfirmed mutation in the same invocation; the next explicit retry reads first.
    snapshot = patch(plan(snapshot).version, AudioTrackClip(
        clipId = assetId, assetId = assetId, role = AudioTrackRole.VOICEOVER,
        outStartMs = outStartMs.coerceAtLeast(0L), srcStartMs = 0L, srcEndMs = probe.durationMs,
        volume = 1.15f, fadeInMs = 30, fadeOutMs = 60, duckUnderSpeech = false, looping = false,
    ))
    check(attached(snapshot)) { "录音轨道尚未确认挂载，请重试" }
    return snapshot
}
