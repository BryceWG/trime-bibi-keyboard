package com.osfans.trime.link

/**
 * One local binding attempt. Remote IDs can be reused after a service restart.
 * Phase transitions and callback delivery are serialized on the IME main thread.
 */
internal class AsrkbSpeechSession(
    val generation: Long,
    private val inputConnection: Any?,
) {
    enum class Phase { Holding, Finishing, Correcting }

    var phase = Phase.Holding
        private set
    var sessionId = -1
    val blocksNewSession get() = phase != Phase.Correcting

    // The main thread reads this only after joining the PCM writer.
    var hasPcmFrame = false

    fun beginFinish(): Boolean {
        if (phase != Phase.Holding) return false
        phase = Phase.Finishing
        return true
    }

    fun onInputTargetLost(stopRecording: () -> Unit, finishCorrection: () -> Unit) {
        when (phase) {
            Phase.Holding -> stopRecording()
            Phase.Finishing -> Unit // Generation already revoked text delivery; keep the remote session.
            Phase.Correcting -> finishCorrection()
        }
    }

    // Called only after accepts() on Main. Consume the final before calling the editor,
    // even if it refuses the commit: retrying could insert the same text twice.
    fun <T : Any> commitFinal(currentGeneration: Long, connection: T?, commit: (T) -> Boolean): Boolean {
        if (!blocksNewSession || connection == null || !canWrite(currentGeneration, connection)) return false
        phase = Phase.Correcting
        return commit(connection)
    }

    fun accepts(current: AsrkbSpeechSession?, callbackId: Int): Boolean = current === this && callbackId > 0 && callbackId == sessionId && blocksNewSession

    fun canWrite(currentGeneration: Long, currentConnection: Any?): Boolean = generation > 0 && generation == currentGeneration &&
        inputConnection != null && inputConnection === currentConnection
}
