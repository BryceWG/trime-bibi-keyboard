package com.osfans.trime.link

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class AsrkbSpeechSessionTest :
    FunSpec({
        val editor = AsrkbEditorIdentity("app", 1, 1, 0)

        test("finishInput and subsequent startInput revoke delivery but do not interrupt pending recognition") {
            val tracker = AsrkbEditorGenerationTracker()
            val connection = Any()
            val session = AsrkbSpeechSession(tracker.onStartInput(editor, false), connection)
            session.sessionId = 7
            session.beginFinish() shouldBe true
            session.beginFinish() shouldBe false

            tracker.onFinishInput()
            session.onInputTargetLost({ error("already stopped") }, { error("premature unbind") })
            tracker.onStartInput(editor, false)
            session.onInputTargetLost({ error("already stopped") }, { error("premature unbind") })

            session.blocksNewSession shouldBe true
            session.accepts(session, 7) shouldBe true
            session.canWrite(tracker.currentGeneration, connection) shouldBe false
        }

        test("same editor restart retains delivery only on the original input connection") {
            val tracker = AsrkbEditorGenerationTracker()
            val connection = Any()
            val session = AsrkbSpeechSession(tracker.onStartInput(editor, false), connection)
            val generation = tracker.onStartInput(editor, true)
            session.canWrite(generation, connection) shouldBe true
            session.canWrite(generation, Any()) shouldBe false
            session.canWrite(generation, null) shouldBe false
            session.canWrite(tracker.onStartInput(editor.copy(packageName = "other"), true), connection) shouldBe false
        }

        test("a streaming final consumes the session before calling the editor") {
            val connection = Any()
            val session = AsrkbSpeechSession(1, connection).apply { sessionId = 7 }

            session.commitFinal(1, connection) {
                session.accepts(session, 7) shouldBe false
                session.beginFinish() shouldBe false
                it === connection
            } shouldBe true
            session.phase shouldBe AsrkbSpeechSession.Phase.Correcting
        }

        test("editor loss while holding stops capture once, then protects pending recognition") {
            val session = AsrkbSpeechSession(1, Any())
            var stops = 0
            repeat(2) {
                session.onInputTargetLost({
                    stops++
                    session.beginFinish()
                }, { error("not correcting") })
            }
            stops shouldBe 1
            session.phase shouldBe AsrkbSpeechSession.Phase.Finishing
        }

        test("callbacks queued before start returns are checked at delivery, including reused IDs") {
            val session = AsrkbSpeechSession(1, Any())
            val queued = { current: AsrkbSpeechSession? -> session.accepts(current, 1) }
            session.sessionId = 1
            queued(session) shouldBe true
            session.accepts(session, 2) shouldBe false
            queued(null) shouldBe false
            val next = AsrkbSpeechSession(1, Any()).apply { sessionId = 1 }
            queued(next) shouldBe false
        }

        test("invalid delivery targets are never written and a rejected commit is not retried") {
            val connection = Any()
            val session = AsrkbSpeechSession(1, connection).apply { sessionId = 9 }
            session.commitFinal<Any>(1, null) { error("missing connection") } shouldBe false
            session.commitFinal(2, connection) { error("stale generation") } shouldBe false
            session.commitFinal(1, Any()) { error("wrong connection") } shouldBe false
            var attempts = 0
            session.commitFinal(1, connection) {
                attempts++
                false
            } shouldBe false
            session.commitFinal(1, connection) { error("duplicate final") } shouldBe false
            attempts shouldBe 1
        }

        test("unchanged final text ends observation at timeout without a correction report") {
            val tracker = AsrkbCorrectionTracker(timeoutMs = 10)
            val committed = AsrkbCursorSnapshot("voice", "")
            tracker.start(7, 1, AsrkbCursorSnapshot("", ""), "voice", committed, 0) shouldBe true
            tracker.update(1, committed, 9) shouldBe null
            tracker.isActive() shouldBe true
            tracker.update(1, committed, 10) shouldBe null
            tracker.isActive() shouldBe false
        }

        test("final writes once to the original connection and ignores additional recognition callbacks") {
            val connection = Any()
            val session = AsrkbSpeechSession(1, connection).apply { sessionId = 9 }
            session.beginFinish()
            var attempts = 0
            session.commitFinal(1, connection) {
                attempts++
                it === connection
            } shouldBe true
            session.commitFinal(1, connection) { error("duplicate final") } shouldBe false
            attempts shouldBe 1
            session.accepts(session, 9) shouldBe false
            session.blocksNewSession shouldBe false
            var settled = false
            session.onInputTargetLost({ error("not recording") }, { settled = true })
            settled shouldBe true
        }
    })
