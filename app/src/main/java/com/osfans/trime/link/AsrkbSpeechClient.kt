/*
 * Minimal external AIDL client to link with BiBi Keyboard (asr-keyboard)
 * via raw Binder transact calls (push PCM mode).
 */
package com.osfans.trime.link

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.inputmethod.InputConnection
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.math.max

object AsrkbSpeechClient {
    @Volatile
    var onHoldingChanged: ((Boolean) -> Unit)? = null

    private var bound = false
    private var connection: ServiceConnection? = null
    private var remote: IBinder? = null
    private var callbackBinder: IBinder? = null
    private var active: AsrkbSpeechSession? = null
    private var finishTimeout: Job? = null
    private var ctxRef: TrimeInputMethodService? = null
    private var audioJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private val recordingAudioFocusOwner = AsrkbRecordingAudioFocusSessionOwner()
    private val editorGeneration = AsrkbEditorGenerationTracker()
    private var initialInputContext: AsrkbCursorSnapshot? = null
    private val correctionTracker = AsrkbCorrectionTracker()
    private var correctionJob: Job? = null
    private var editorEventJob: Job? = null
    private var negotiationJob: Job? = null
    private val negotiationGate = AsrkbNegotiationGate()

    fun startHoldSession(service: TrimeInputMethodService) {
        if (isBusy()) return

        // A correction report can outlive the gesture that requested the next session.
        val owner = AsrkbSpeechSession(editorGeneration.currentGeneration, service.currentInputConnection)
        if (active != null) {
            val report = takeCorrectionReport("next_session")
            val gesture = VoiceOverlayUiBridge.onDone
            if (report != null) {
                val dispatched = dispatchEditReport(report) {
                    if (gesture == null || gesture !== VoiceOverlayUiBridge.onDone) return@dispatchEditReport
                    if (owner.canWrite(editorGeneration.currentGeneration, service.currentInputConnection)) {
                        startHoldSession(service)
                    } else {
                        gesture()
                    }
                }
                if (dispatched) return
            }
            unbind(clearUi = false)
        }

        active = owner
        ctxRef = service
        notifyHoldingChanged(true)
        val info = service.currentInputEditorInfo
        val inputType = info.inputType
        val imeOptions = info.imeOptions

        val conn =
            object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (active !== owner || !isHolding()) return
                    val ctx = ctxRef ?: return
                    try {
                        val b = binder ?: throw IllegalStateException("no binder")
                        remote = b

                        // The service may call us synchronously *before* returning the ID.
                        // Always enqueue and re-check ownership on Main, never Main.immediate.
                        fun deliver(id: Int, action: () -> Unit) {
                            ctx.lifecycleScope.launch(Dispatchers.Main) {
                                if (owner.accepts(active, id)) action()
                            }
                        }

                        val cbBinder =
                            object : Binder() {
                                override fun onTransact(
                                    code: Int,
                                    data: Parcel,
                                    reply: Parcel?,
                                    flags: Int,
                                ): Boolean {
                                    return try {
                                        when (code) {
                                            CB_onState -> {
                                                data.enforceInterface(DESCRIPTOR_CB)
                                                data.readInt() // session ID
                                                data.readInt() // remote state is not the local recording lifecycle
                                                data.readString()
                                                reply?.writeNoException()
                                                true
                                            }
                                            CB_onPartial -> {
                                                data.enforceInterface(DESCRIPTOR_CB)
                                                val id = data.readInt()
                                                val text = data.readString() ?: ""
                                                deliver(id) {
                                                    val connection = ctx.currentInputConnection
                                                    if (owner.canWrite(editorGeneration.currentGeneration, connection)) {
                                                        connection?.setComposingText(text, 1)
                                                    }
                                                }
                                                reply?.writeNoException()
                                                true
                                            }
                                            CB_onFinal -> {
                                                data.enforceInterface(DESCRIPTOR_CB)
                                                val id = data.readInt()
                                                val text = data.readString() ?: ""
                                                deliver(id) { handleFinal(ctx, owner, text) }
                                                reply?.writeNoException()
                                                true
                                            }
                                            CB_onError -> {
                                                data.enforceInterface(DESCRIPTOR_CB)
                                                val id = data.readInt()
                                                val codeVal = data.readInt()
                                                val msg = data.readString()
                                                deliver(id) {
                                                    toast(ctx, mapCallbackError(ctx, codeVal, msg))
                                                    unbind()
                                                }
                                                reply?.writeNoException()
                                                true
                                            }
                                            CB_onAmplitude -> {
                                                data.enforceInterface(DESCRIPTOR_CB)
                                                val id = data.readInt()
                                                val amp = data.readFloat()
                                                deliver(id) {
                                                    if (isHolding()) VoiceOverlayUiBridge.onAmplitude?.invoke(amp)
                                                }
                                                reply?.writeNoException()
                                                true
                                            }
                                            IBinder.INTERFACE_TRANSACTION -> {
                                                reply?.writeString(DESCRIPTOR_CB)
                                                true
                                            }
                                            else -> super.onTransact(code, data, reply, flags)
                                        }
                                    } catch (t: Throwable) {
                                        Timber.w(t, "callback transact handle failed (code=$code)")
                                        false
                                    }
                                }
                            }
                        callbackBinder = cbBinder

                        val data = Parcel.obtain()
                        val reply = Parcel.obtain()
                        var sid = -999
                        try {
                            data.writeInterfaceToken(DESCRIPTOR_SVC)
                            // push PCM mode: presence=0 means no SpeechConfig; server follows its current settings
                            data.writeInt(0)
                            data.writeStrongBinder(cbBinder)
                            b.transact(TRANSACTION_startPcmSession, data, reply, 0)
                            reply.readException()
                            sid = reply.readInt()
                        } finally {
                            try {
                                data.recycle()
                            } catch (t: Throwable) {
                                Timber.w(t, "data.recycle failed")
                            }
                            try {
                                reply.recycle()
                            } catch (t: Throwable) {
                                Timber.w(t, "reply.recycle failed")
                            }
                        }

                        if (sid <= 0) {
                            toast(ctx, mapStartError(ctx, sid))
                            unbind()
                        } else {
                            owner.sessionId = sid
                            val generation = owner.generation
                            val inputConnection = ctx.currentInputConnection?.takeIf {
                                owner.canWrite(editorGeneration.currentGeneration, it) &&
                                    AsrkbEditorPrivacy.isEligible(inputType, imeOptions)
                            }
                            val token = negotiationGate.begin(sid, generation, inputConnection)
                            negotiationJob = ctx.lifecycleScope.launch {
                                var negotiatedContext: AsrkbCursorSnapshot? = null
                                val correctionEnabled = negotiateOptionalInputThenContinue(
                                    queryRequirements = {
                                        withContext(Dispatchers.IO) { queryInputRequirements(b, sid) }
                                    },
                                    attachInputContext = { requirements ->
                                        withContext(Dispatchers.IO) {
                                            attachInputContextIfRequested(
                                                binder = b,
                                                token = token,
                                                requirements = requirements,
                                                inputType = inputType,
                                                imeOptions = imeOptions
                                            )?.also { negotiatedContext = it } != null
                                        }
                                    },
                                    continueOriginalAsr = {
                                        if (negotiationGate.isCurrent(token)) startAudioStreaming(ctx, owner, b)
                                    }
                                )
                                if (negotiationGate.isCurrent(token)) {
                                    initialInputContext = negotiatedContext.takeIf { correctionEnabled }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Timber.w(t, "bind/start failed")
                        toast(ctx, ctx.getString(R.string.asrkb_err_connect_failed))
                        unbind()
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (active === owner) unbind()
                }
            }

        connection = conn
        val candidates =
            listOf(
                ComponentName("com.brycewg.asrkb.pro", "com.brycewg.asrkb.api.ExternalSpeechService"),
                ComponentName("com.brycewg.asrkb", "com.brycewg.asrkb.api.ExternalSpeechService"),
            )
        for (c in candidates) {
            val intent = Intent().apply { component = c }
            try {
                bound = service.bindService(intent, conn, Context.BIND_AUTO_CREATE)
                if (bound) break
            } catch (t: Throwable) {
                Timber.d(t, "bind attempt failed: ${c.packageName}")
            }
        }
        if (!bound) {
            toast(service, service.getString(R.string.asrkb_err_service_not_found))
            unbind()
        }
    }

    fun stopHoldSession() {
        val owner = active ?: return
        val scope = ctxRef?.lifecycleScope ?: return
        if (!owner.beginFinish()) return
        notifyHoldingChanged(false)
        cancelNegotiation()
        val writer = audioJob
        stopAudioStreaming()
        runCatching { VoiceOverlayUiBridge.onDone?.invoke() }

        // finishPcm only closes the audio stream. Keep this binding until final/error,
        // including when Android finishes or replaces the original input meanwhile.
        finishTimeout = scope.launch {
            delay(FINAL_TIMEOUT_MS)
            if (active === owner && owner.phase == AsrkbSpeechSession.Phase.Finishing) {
                Timber.w("Timed out waiting for ASRKB final")
                unbind()
            }
        }
        scope.launch {
            writer?.join()
            if (active !== owner || owner.phase != AsrkbSpeechSession.Phase.Finishing) return@launch
            if (owner.hasPcmFrame) finishPcmSession() else cancelAndUnbind()
        }
    }

    fun isHolding() = active?.phase == AsrkbSpeechSession.Phase.Holding

    internal fun isBusy() = active?.blocksNewSession == true

    private fun notifyHoldingChanged(holding: Boolean) {
        runCatching { onHoldingChanged?.invoke(holding) }
            .onFailure { Timber.w(it, "onHoldingChanged failed") }
    }

    internal fun onServiceDestroyed(service: TrimeInputMethodService) {
        if (ctxRef !== service) return
        unbind()
    }

    private fun cancelAndUnbind() {
        cancelSession()
        unbind()
    }

    private fun unbind(clearUi: Boolean = true) {
        val wasHolding = isHolding()
        active = null
        finishTimeout?.cancel()
        finishTimeout = null
        if (clearUi) {
            runCatching { VoiceOverlayUiBridge.onDone?.invoke() }
            VoiceOverlayUiBridge.clear()
        }
        callbackBinder = null
        cancelNegotiation()
        correctionJob?.cancel()
        correctionJob = null
        editorEventJob?.cancel()
        editorEventJob = null
        correctionTracker.cancel()
        val ctx = ctxRef
        stopAudioStreaming()

        val conn = connection
        if (bound && conn != null && ctx != null) {
            try {
                ctx.unbindService(conn)
            } catch (t: Throwable) {
                Timber.w(t, "unbindService failed")
            }
        }

        bound = false
        connection = null
        remote = null
        ctxRef = null
        if (wasHolding) notifyHoldingChanged(false)
        initialInputContext = null
    }

    private fun finishPcmSession() {
        val b = remote ?: return
        val sid = active?.sessionId ?: return

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SVC)
            data.writeInt(sid)
            check(b.transact(TRANSACTION_finishPcm, data, reply, 0))
            reply.readException()
        } catch (t: Throwable) {
            Timber.w(t, "finishPcmSession failed")
            cancelAndUnbind()
        } finally {
            try {
                data.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "data.recycle failed")
            }
            try {
                reply.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "reply.recycle failed")
            }
        }
    }

    private fun cancelSession() {
        val b = remote ?: return
        val sid = active?.sessionId ?: return
        if (sid <= 0) return

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SVC)
            data.writeInt(sid)
            b.transact(TRANSACTION_cancelSession, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Timber.w(t, "cancelSession failed")
        } finally {
            try {
                data.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "data.recycle failed")
            }
            try {
                reply.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "reply.recycle failed")
            }
        }
    }

    private fun queryInputRequirements(binder: IBinder, sid: Int): Int? {
        return optionalTransactionInt(binder, TRANSACTION_getInputRequirements) { data ->
            data.writeInt(sid)
        }
    }

    private fun attachInputContextIfRequested(
        binder: IBinder,
        token: AsrkbNegotiationToken,
        requirements: Int,
        inputType: Int,
        imeOptions: Int
    ): AsrkbCursorSnapshot? {
        if (requirements == 0 || !negotiationGate.isCurrent(token)) return null
        val connection = token.connection as? InputConnection ?: return null
        val inputContext = captureInputContext(connection) ?: return null
        if (!negotiationGate.isCurrent(token)) return null
        val attached = optionalTransactionInt(binder, TRANSACTION_setInputContext) { data ->
            data.writeInt(token.sessionId)
            data.writeLong(token.generation)
            data.writeInt(inputType)
            data.writeInt(imeOptions)
            data.writeString(inputContext.beforeCursor)
            data.writeString(inputContext.afterCursor)
        } == 1
        return inputContext.takeIf { attached }
    }

    private fun handleFinal(service: TrimeInputMethodService, owner: AsrkbSpeechSession, finalText: String) {
        val wasHolding = isHolding()
        val committed = owner.commitFinal(editorGeneration.currentGeneration, service.currentInputConnection) {
            service.commitVoiceText(it, finalText)
        }
        if (active !== owner) return
        if (wasHolding && !isHolding()) notifyHoldingChanged(false)
        val initial = initialInputContext
        if (!committed || initial == null) {
            unbind()
            return
        }

        finishTimeout?.cancel()
        finishTimeout = null
        cancelNegotiation()
        stopAudioStreaming()

        runCatching { VoiceOverlayUiBridge.onDone?.invoke() }
        VoiceOverlayUiBridge.clear()

        correctionJob = service.lifecycleScope.launch {
            delay(COMMIT_VERIFY_DELAY_MS)
            val afterCommit = captureCorrectionContext(service, owner)
            if (afterCommit == null || !correctionTracker.start(
                    sessionId = owner.sessionId,
                    generation = owner.generation,
                    initial = initial,
                    finalText = finalText,
                    committed = afterCommit,
                    nowMs = SystemClock.uptimeMillis()
                )
            ) {
                unbind(clearUi = false)
                return@launch
            }

            while (correctionTracker.isActive()) {
                delay(CORRECTION_POLL_MS)
                val snapshot = captureCorrectionContext(service, owner)
                if (snapshot == null) {
                    val report = correctionTracker.finishLast(owner.generation, "finish_input")
                    if (report != null && dispatchEditReport(report)) return@launch
                    unbind(clearUi = false)
                    return@launch
                }
                updateCorrection(owner, snapshot)
            }
        }
    }

    private suspend fun captureCorrectionContext(
        service: TrimeInputMethodService,
        owner: AsrkbSpeechSession
    ): AsrkbCursorSnapshot? {
        val connection = service.currentInputConnection ?: return null
        if (!owner.canWrite(editorGeneration.currentGeneration, connection)) return null
        val snapshot = withContext(Dispatchers.IO) { captureInputContext(connection) }
        // Restarting an editor can replace its connection without changing the generation.
        return snapshot?.takeIf {
            active === owner && owner.canWrite(editorGeneration.currentGeneration, service.currentInputConnection)
        }
    }

    private fun takeCorrectionReport(reason: String): AsrkbCorrectionReport? {
        val owner = active ?: return null
        if (!correctionTracker.isActive()) return null
        val snapshot = ctxRef?.currentInputConnection
            ?.takeIf { owner.canWrite(editorGeneration.currentGeneration, it) }
            ?.let(::captureInputContext)
        return if (snapshot != null) {
            correctionTracker.finish(owner.generation, snapshot, reason)
        } else {
            correctionTracker.finishLast(owner.generation, reason)
        }
    }

    internal fun onStartInput(
        info: EditorInfo,
        restarting: Boolean
    ) {
        val previous = editorGeneration.currentGeneration
        val current = editorGeneration.onStartInput(info.asAsrkbEditorIdentity(), restarting)
        if (current != previous) onInputTargetLost("next_session")
    }

    internal fun onFinishInput() {
        editorGeneration.onFinishInput()
        onInputTargetLost("finish_input")
    }

    private fun onInputTargetLost(reason: String) {
        active?.onInputTargetLost(::stopHoldSession) {
            val report = takeCorrectionReport(reason)
            if (report == null || !dispatchEditReport(report)) unbind()
        }
    }

    internal fun onEditorAction() {
        if (!correctionTracker.isActive()) return
        val report = takeCorrectionReport("editor_action")
        if (report == null || !dispatchEditReport(report)) unbind(clearUi = false)
    }

    internal fun onEditorEvent(service: TrimeInputMethodService) {
        val owner = active ?: return
        if (!correctionTracker.isActive()) return
        editorEventJob?.cancel()
        editorEventJob = service.lifecycleScope.launch {
            val snapshot = captureCorrectionContext(service, owner) ?: return@launch
            updateCorrection(owner, snapshot)
        }
    }

    private fun updateCorrection(owner: AsrkbSpeechSession, snapshot: AsrkbCursorSnapshot) {
        val report = correctionTracker.update(
            generation = owner.generation,
            snapshot = snapshot,
            nowMs = SystemClock.uptimeMillis()
        )
        // Unchanged text also ends observation on timeout, but produces no report.
        if (correctionTracker.isActive()) return
        if (report == null || !dispatchEditReport(report)) unbind(clearUi = false)
    }

    private fun dispatchEditReport(
        report: AsrkbCorrectionReport,
        afterUnbind: () -> Unit = {}
    ): Boolean {
        val owner = active ?: return false
        val binder = remote ?: return false
        val scope = ctxRef?.lifecycleScope ?: return false
        // A late poll must not unbind while the report is handing off to the next gesture.
        correctionJob?.cancel()
        editorEventJob?.cancel()
        launchAsrkbEditReport(
            scope = scope,
            report = report,
            submit = { reportEdit(binder, it) },
            onComplete = {
                scope.launch(Dispatchers.Main) {
                    if (active === owner) {
                        unbind(clearUi = false)
                        afterUnbind()
                    }
                }
            }
        )
        return true
    }

    private fun reportEdit(binder: IBinder, report: AsrkbCorrectionReport) {
        val result = optionalTransactionInt(binder, TRANSACTION_reportEdit) { data ->
            data.writeInt(report.sessionId)
            data.writeLong(report.generation)
            data.writeString(report.snapshot.beforeCursor)
            data.writeString(report.snapshot.afterCursor)
            data.writeString(report.reason)
        }
        if (result != 1) Timber.w("Correction report rejected: reason=${report.reason}, result=$result")
    }

    private fun cancelNegotiation() {
        negotiationGate.invalidate()
        negotiationJob?.cancel()
        negotiationJob = null
    }

    private fun EditorInfo.asAsrkbEditorIdentity() = AsrkbEditorIdentity(
        packageName = packageName.orEmpty(),
        fieldId = fieldId,
        inputType = inputType,
        imeOptions = imeOptions
    )

    private fun captureInputContext(connection: InputConnection): AsrkbCursorSnapshot? {
        return try {
            val before = connection.getTextBeforeCursor(AsrkbCursorSnapshot.MAX_CONTEXT_CHARS, 0)
                ?.toString() ?: return null
            val after = connection.getTextAfterCursor(AsrkbCursorSnapshot.MAX_CONTEXT_CHARS, 0)
                ?.toString() ?: return null
            AsrkbCursorSnapshot(before, after).bounded()
        } catch (t: Throwable) {
            Timber.d(t, "Input context unavailable")
            null
        }
    }

    private inline fun optionalTransactionInt(
        binder: IBinder,
        code: Int,
        fill: (Parcel) -> Unit
    ): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_SVC)
            fill(data)
            if (!binder.transact(code, data, reply, 0)) return null
            reply.readException()
            reply.readInt()
        } catch (t: Throwable) {
            Timber.d(t, "Optional ASRKB transaction unsupported (code=$code)")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun startAudioStreaming(service: TrimeInputMethodService, owner: AsrkbSpeechSession, binder: IBinder) {
        stopAudioStreaming()

        val permGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (!permGranted) {
            val intent =
                Intent(service, MicPermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            try {
                service.startActivity(intent)
            } catch (t: Throwable) {
                Timber.w(t, "Failed to start MicPermissionActivity")
                toast(service, service.getString(R.string.asrkb_client_need_mic_permission))
            }
            unbind()
            return
        }

        acquireRecordingAudioFocusIfEnabled(service)

        audioJob =
            service.lifecycleScope.launch(Dispatchers.IO) {
                val sr = 16000
                val ch = AudioFormat.CHANNEL_IN_MONO
                val fmt = AudioFormat.ENCODING_PCM_16BIT
                val minBuf = AudioRecord.getMinBufferSize(sr, ch, fmt)
                val bytesPerSample = 2
                val chunkBytes = (sr * 200 / 1000) * bytesPerSample
                val bufSize = max(minBuf, chunkBytes * 2)

                fun createAudioRecord(source: Int): AudioRecord? {
                    val rec =
                        try {
                            AudioRecord(
                                source,
                                sr,
                                ch,
                                fmt,
                                bufSize,
                            )
                        } catch (t: Throwable) {
                            Timber.w(t, "AudioRecord construct failed (source=$source)")
                            null
                        }
                    if (rec == null) return null
                    if (rec.state != AudioRecord.STATE_INITIALIZED) {
                        Timber.w("AudioRecord not initialized (source=$source, state=${rec.state})")
                        runCatching { rec.release() }
                        return null
                    }
                    if (isActive) {
                        try {
                            rec.startRecording()
                            return rec
                        } catch (t: Throwable) {
                            Timber.w(t, "AudioRecord start failed (source=$source)")
                        }
                    }
                    runCatching { rec.release() }
                    return null
                }

                val rec = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    ?: createAudioRecord(MediaRecorder.AudioSource.MIC)
                if (rec == null) {
                    withContext(Dispatchers.Main) {
                        toast(service, service.getString(R.string.asrkb_err_audio_record_failed))
                        unbind()
                    }
                    return@launch
                }

                // Only this job reads and releases its recorder. The main thread can stop
                // a pending read, but cannot replace this job's binder, ID or audio source.
                try {
                    withContext(Dispatchers.Main) { audioRecord = rec }
                    val chunk = ByteArray(chunkBytes)
                    while (isActive) {
                        val n = runCatching { rec.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                        if (!isActive) break
                        if (n < 0) {
                            withContext(Dispatchers.Main) { stopHoldSession() }
                            break
                        }
                        if (n == 0) {
                            delay(10)
                            continue
                        }
                        if (writePcmFrame(binder, owner.sessionId, chunk, n, sr, 1) && !owner.hasPcmFrame) {
                            owner.hasPcmFrame = true
                            withContext(Dispatchers.Main) { VoiceOverlayUiBridge.onRecordingStarted?.invoke() }
                        }
                    }
                } finally {
                    runCatching { rec.release() }.onFailure { Timber.w(it, "AudioRecord release failed") }
                }
            }
    }

    private fun stopAudioStreaming() {
        try {
            audioJob?.cancel()
        } catch (t: Throwable) {
            Timber.w(t, "audioJob.cancel failed")
        } finally {
            audioJob = null
        }

        val rec = audioRecord
        if (rec != null) {
            try {
                rec.stop()
            } catch (t: Throwable) {
                Timber.w(t, "AudioRecord stop failed")
            }
            audioRecord = null
        }

        recordingAudioFocusOwner.release()
    }

    private fun acquireRecordingAudioFocusIfEnabled(service: TrimeInputMethodService) {
        val enabled =
            AppPrefs.defaultInstance().general.asrkbDuckMediaOnRecordEnabled.getValue()
        if (!enabled) {
            Timber.d("ASRKB media avoidance disabled; skip audio focus request")
            return
        }

        val executor = ContextCompat.getMainExecutor(service)
        lateinit var controller: AsrkbRecordingAudioFocusController
        controller =
            AsrkbRecordingAudioFocusController(service) { loss ->
                Timber.w("ASRKB recording audio focus lost: $loss")
                executor.execute {
                    if (recordingAudioFocusOwner.owns(controller) && isHolding()) {
                        stopHoldSession()
                    }
                }
            }
        if (!recordingAudioFocusOwner.acquire(controller)) {
            Timber.w("ASRKB recording continues without audio focus")
        }
    }

    private fun writePcmFrame(b: IBinder, sid: Int, buf: ByteArray, len: Int, sr: Int, ch: Int): Boolean {

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SVC)
            data.writeInt(sid)
            if (len == buf.size) {
                data.writeByteArray(buf)
            } else {
                data.writeByteArray(buf.copyOf(len))
            }
            data.writeInt(sr)
            data.writeInt(ch)
            if (!b.transact(TRANSACTION_writePcm, data, reply, 0)) return false
            reply.readException()
            return true
        } catch (t: Throwable) {
            Timber.w(t, "writePcm transact failed")
            return false
        } finally {
            try {
                data.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "data.recycle failed")
            }
            try {
                reply.recycle()
            } catch (t: Throwable) {
                Timber.w(t, "reply.recycle failed")
            }
        }
    }

    private fun toast(ctx: Context, msg: String) {
        try {
            ContextCompat.getMainExecutor(ctx).execute {
                ctx.toast(msg)
            }
        } catch (t: Throwable) {
            Timber.w(t, "Toast failed")
        }
    }

    private fun mapStartError(ctx: Context, code: Int): String {
        return when (code) {
            -2 -> ctx.getString(R.string.asrkb_err_busy)
            -3 -> ctx.getString(R.string.asrkb_err_feature_disabled)
            -5 -> ctx.getString(R.string.asrkb_err_unsupported)
            else -> ctx.getString(R.string.asrkb_err_start_failed_with_code, code)
        }
    }

    private fun mapCallbackError(ctx: Context, code: Int, msg: String?): String {
        return when (code) {
            403 -> ctx.getString(R.string.asrkb_err_feature_disabled)
            else -> ctx.getString(R.string.asrkb_err_service_error_with_code, code)
        }.let { base ->
            if (msg.isNullOrBlank()) base else "$base: $msg"
        }
    }

    private const val DESCRIPTOR_SVC = "com.brycewg.asrkb.aidl.IExternalSpeechService"
    private const val TRANSACTION_cancelSession = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val TRANSACTION_startPcmSession = IBinder.FIRST_CALL_TRANSACTION + 6
    private const val TRANSACTION_writePcm = IBinder.FIRST_CALL_TRANSACTION + 7
    private const val TRANSACTION_finishPcm = IBinder.FIRST_CALL_TRANSACTION + 8
    private const val TRANSACTION_getInputRequirements = IBinder.FIRST_CALL_TRANSACTION + 9
    private const val TRANSACTION_setInputContext = IBinder.FIRST_CALL_TRANSACTION + 10
    private const val TRANSACTION_reportEdit = IBinder.FIRST_CALL_TRANSACTION + 11

    private const val FINAL_TIMEOUT_MS = 180_000L
    private const val COMMIT_VERIFY_DELAY_MS = 40L
    private const val CORRECTION_POLL_MS = 1_000L

    private const val DESCRIPTOR_CB = "com.brycewg.asrkb.aidl.ISpeechCallback"
    private const val CB_onState = IBinder.FIRST_CALL_TRANSACTION + 0
    private const val CB_onPartial = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val CB_onFinal = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val CB_onError = IBinder.FIRST_CALL_TRANSACTION + 3
    private const val CB_onAmplitude = IBinder.FIRST_CALL_TRANSACTION + 4
}
