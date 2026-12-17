package com.example.mclightingapp.audio

/** Tracks only Music Reactive Lighting, separately from the other Lab instruments. */
internal class ModulationCaptureState {
    enum class Phase { STARTING, RUNNING, STOPPING, STOPPED, ERROR }
    data class Snapshot(val id: Long = 0, val phase: Phase = Phase.STOPPED, val reason: String? = null) {
        val busy get() = phase == Phase.STARTING || phase == Phase.RUNNING || phase == Phase.STOPPING
    }

    @Volatile var snapshot = Snapshot()
        private set

    @Synchronized fun begin(): Long? {
        if (snapshot.busy) return null
        val id = snapshot.id + 1
        snapshot = Snapshot(id, Phase.STARTING)
        return id
    }

    @Synchronized fun running(id: Long) {
        if (snapshot.id == id && snapshot.phase == Phase.STARTING) snapshot = Snapshot(id, Phase.RUNNING)
    }

    @Synchronized fun stopping(id: Long, reason: String? = null) {
        if (snapshot.id == id && (snapshot.phase == Phase.STARTING || snapshot.phase == Phase.RUNNING)) {
            snapshot = Snapshot(id, Phase.STOPPING, reason)
        }
    }

    @Synchronized fun finish(id: Long, reason: String? = null) {
        if (snapshot.id != id || !snapshot.busy) return
        val failure = snapshot.reason ?: reason
        snapshot = Snapshot(id, if (failure == null) Phase.STOPPED else Phase.ERROR, failure)
    }

    companion object {
        const val EXTRA = "modulationCaptureId"
        val current = ModulationCaptureState()
    }
}
