/*
 * SPDX-FileCopyrightText: 2026 BryceWG
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.link

import com.osfans.trime.ime.core.TrimeInputMethodService

/**
 * Shared controller for the ASRKB hold-to-talk session and overlay callbacks.
 * It keeps the UI bridge wiring out of keyboard/tool-bar entry points so future merges stay smaller.
 */
internal class AsrkbVoiceHoldSessionController(
    private val service: TrimeInputMethodService,
    private val showOverlay: () -> Unit,
    private val startWave: () -> Unit,
    private val updateAmplitude: (Float) -> Unit,
    private val hideOverlay: () -> Unit,
    private val onSessionFinished: (() -> Unit)? = null,
) {
    private var finishGesture: (() -> Unit)? = null

    private fun isRunning(): Boolean = finishGesture != null && finishGesture === VoiceOverlayUiBridge.onDone

    fun start() {
        if (isRunning()) return
        if (AsrkbSpeechClient.isBusy()) {
            if (!AsrkbSpeechClient.isHolding()) onSessionFinished?.invoke()
            return
        }

        showOverlay()

        // The client delivers these on Main after validating the session.
        VoiceOverlayUiBridge.onRecordingStarted = startWave
        VoiceOverlayUiBridge.onAmplitude = updateAmplitude
        finishGesture = ::finish
        VoiceOverlayUiBridge.onDone = finishGesture
        AsrkbSpeechClient.startHoldSession(service)
    }

    fun stopIfStarted() {
        if (!isRunning()) return
        stop()
    }

    fun stop() {
        finish()
        if (AsrkbSpeechClient.isHolding()) {
            AsrkbSpeechClient.stopHoldSession()
        }
    }

    private fun finish() {
        finishGesture = null
        VoiceOverlayUiBridge.clear()
        hideOverlay()
        onSessionFinished?.invoke()
    }
}
