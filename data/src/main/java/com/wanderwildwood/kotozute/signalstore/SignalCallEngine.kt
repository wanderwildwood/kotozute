package com.wanderwildwood.kotozute.signalstore

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.wanderwildwood.kotozute.repository.SignalCallControl
import com.wanderwildwood.kotozute.repository.SignalCallState
import com.wanderwildwood.kotozute.repository.SignalCallState.EndReason
import io.reactivex.Observable
import io.reactivex.subjects.BehaviorSubject
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.ringrtc.AudioConfig
import org.signal.ringrtc.CallException
import org.signal.ringrtc.CallId
import org.signal.ringrtc.CallManager
import org.signal.ringrtc.CallSummary
import org.signal.ringrtc.CameraControl
import org.signal.ringrtc.HttpHeader
import org.signal.ringrtc.NetworkRoute
import org.signal.ringrtc.Remote
import org.signal.ringrtc.VideoConfig
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.VideoSink
import org.whispersystems.signalservice.api.messages.calls.AnswerMessage
import org.whispersystems.signalservice.api.messages.calls.BusyMessage
import org.whispersystems.signalservice.api.messages.calls.HangupMessage
import org.whispersystems.signalservice.api.messages.calls.IceUpdateMessage
import org.whispersystems.signalservice.api.messages.calls.OfferMessage
import org.whispersystems.signalservice.api.messages.calls.SignalServiceCallMessage
import org.whispersystems.signalservice.api.messages.calls.TurnServerInfo
import org.whispersystems.signalservice.internal.push.CallMessage
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Signal voice calls, one to one, through RingRTC.
 *
 * A trimmed port of Signal Android's `SignalCallManager` and the incoming-call half of its
 * action processors (`WebRtcActionProcessor`, `IdleActionProcessor`,
 * `IncomingCallActionProcessor`), with video, group calls, call links and Telecom taken out.
 * Upstream keeps a state object threaded through a dozen processor classes because it has all
 * of those to coordinate; one voice call at a time fits in the fields here.
 *
 * Everything that touches the [CallManager] runs on [worker], one thread, as upstream's
 * `process()` does: RingRTC calls back on its own threads, and a call's steps must not
 * interleave. Sending and the relay-server fetch go to [io], because they wait on the network
 * and the worker must stay free to take the next callback.
 */
internal class SignalCallEngine(
    private val context: Context,
    private val store: SignalStore,
    /** Writes the line in the conversation about how a call went. */
    private val record: (peer: String, callId: Long, at: Long, video: Boolean, outcome: CallOutcome) -> Unit
) : SignalCallControl, CallManager.Observer {

    /** The other end, as RingRTC knows it: by ACI, which is how a call message names its sender. */
    private class Peer(val aci: String) : Remote {
        override fun recipientEquals(other: Remote?): Boolean = other is Peer && other.aci == aci
        override fun toString(): String = "Peer(${aci.take(8)})"
    }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "signal-call") }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "signal-call-io") }

    private val states = BehaviorSubject.createDefault<SignalCallState>(SignalCallState.Idle)

    private var manager: CallManager? = null

    /** The call in hand. One at a time. */
    private var active: Active? = null

    private class Active(
        val peer: Peer,
        var callId: CallId,
        val remoteDevice: Int,
        val video: Boolean,
        val offeredAt: Long,
        /** Placed from here rather than answered here. */
        val outgoing: Boolean = false
    ) {
        var accepted = false
        var connectedAt = 0L
        /**
         * Chosen on the screen, whenever: before an answer it is only remembered, and it is
         * applied the moment the call connects, where the audio track is first enabled.
         */
        var muted = false
        /** Ours, and their phone has said it is ringing. */
        var remoteRinging = false
        var reconnecting = false
        var ended = false
    }

    override fun state(): Observable<SignalCallState> = states.hide()
    override fun current(): SignalCallState = states.value ?: SignalCallState.Idle

    private fun publish(state: SignalCallState) {
        Timber.i("signal calls: now %s", state::class.simpleName)
        states.onNext(state)
    }

    // --- Setting up ---------------------------------------------------------------------------

    /**
     * RingRTC, loaded on the first call rather than at start: it is a large native library, and
     * most runs of the app never see a call.
     */
    private fun managerOrNull(): CallManager? {
        manager?.let { return it }
        return try {
            CallManager.initialize(context.applicationContext, RingRtcLogger, emptyMap())
            // Since RingRTC 2.77 the drawing context and the audio settings belong to the call
            // manager, not to each call, so both live as long as it does. Like upstream, a phone
            // that cannot make the context still gets its calls: there is no picture here.
            val egl = try {
                EglBase.create()
            } catch (e: RuntimeException) {
                Timber.w(e, "signal calls: no EGL context")
                null
            }
            val m = CallManager.createCallManager(this, egl, audioConfig()) ?: return null
            store.selfAciOrNull()?.let { m.setSelfUuid(UUID.fromString(it)) }
            manager = m
            m
        } catch (t: Throwable) {
            // An UnsatisfiedLinkError as much as a CallException: upstream treats a library that
            // will not load as fatal, but here it only means calls cannot be answered, and the
            // messages around them must keep working.
            Timber.w(t, "signal calls: RingRTC would not start")
            null
        }
    }

    // --- Call messages in ---------------------------------------------------------------------

    /**
     * A call message from somebody, handed over by [SignalReceiver]. Upstream's
     * `CallMessageProcessor` plus the validation at the top of `handleReceivedOffer`.
     */
    fun received(
        call: CallMessage,
        from: String,
        sourceDevice: Int,
        serverReceivedAt: Long,
        serverDeliveredAt: Long
    ) = worker.execute {
        try {
            when {
                call.offer != null -> receivedOffer(call.offer!!, from, sourceDevice, serverReceivedAt, serverDeliveredAt)
                call.answer != null -> receivedAnswer(call.answer!!, from, sourceDevice)
                call.iceUpdate.isNotEmpty() -> receivedIce(call.iceUpdate, from, sourceDevice)
                call.hangup != null -> receivedHangup(call.hangup!!, from, sourceDevice)
                call.busy != null -> receivedBusy(call.busy!!, from, sourceDevice)
                // Opaque messages are group calls only.
            }
        } catch (t: Throwable) {
            Timber.w(t, "signal calls: a call message could not be handled")
        }
    }

    private fun receivedOffer(offer: CallMessage.Offer, from: String, device: Int, receivedAt: Long, deliveredAt: Long) {
        val id = offer.id ?: return
        val opaque = offer.opaque?.toByteArray() ?: return
        val video = offer.type == CallMessage.Offer.Type.OFFER_VIDEO_CALL
        // ⛔ Not while the SOCKS proxy is on. A call's audio is WebRTC over UDP to Signal's
        // relays, and RingRTC as Signal ships it has no way to send that through a SOCKS proxy
        // (Molly can only because it builds its own RingRTC). Handing it the offer would start
        // gathering relays at once -- before anyone answers -- straight from this phone's own
        // address. So it never reaches RingRTC, and no reply is sent, so the person's other
        // devices go on ringing. The line in the conversation is the receiver's own ringing
        // note, settled as it already is for a call this phone never answered: missed when it
        // expires, or answered elsewhere when the caller's hangup says so.
        if (SignalNetworkConfig.proxyOn()) {
            Timber.i("signal calls: an offer while the proxy is on; not answering")
            return
        }
        val m = managerOrNull() ?: return

        // Upstream bails out, and records a missed call, when the caller's identity key is not
        // on record: RingRTC needs it to tie the call's keys to the person.
        val remoteKey = store.identityKeyOf(from)?.let { publicKeyBytes(it) }
        val localKey = store.ownIdentityKey()?.let { publicKeyBytes(it) }
        if (remoteKey == null || localKey == null) {
            Timber.w("signal calls: no identity key on record for the caller; not answering")
            return
        }

        val peer = Peer(from)
        val callId = CallId(id)
        if (active == null) {
            active = Active(peer, callId, device, video, receivedAt)
        }
        val ageSec = maxOf(deliveredAt - receivedAt, 0L) / 1000
        Timber.i("signal calls: offer %s from device %d, %d s old", callId, device, ageSec)
        m.receivedOffer(
            callId, peer, device, opaque, ageSec,
            if (video) CallManager.CallMediaType.VIDEO_CALL else CallManager.CallMediaType.AUDIO_CALL,
            store.deviceId(), remoteKey, localKey
        )
    }

    private fun receivedAnswer(answer: CallMessage.Answer, from: String, device: Int) {
        val id = answer.id ?: return
        val opaque = answer.opaque?.toByteArray() ?: return
        val remoteKey = store.identityKeyOf(from)?.let { publicKeyBytes(it) } ?: return
        val localKey = store.ownIdentityKey()?.let { publicKeyBytes(it) } ?: return
        manager?.receivedAnswer(CallId(id), Peer(from), device, opaque, remoteKey, localKey)
    }

    private fun receivedIce(updates: List<CallMessage.IceUpdate>, from: String, device: Int) {
        var id: Long = -1
        val candidates = updates.filter { it.opaque != null && it.id != null }.map {
            id = it.id!!
            it.opaque!!.toByteArray()
        }
        if (candidates.isEmpty()) return
        manager?.receivedIceCandidates(CallId(id), Peer(from), device, candidates)
    }

    private fun receivedHangup(hangup: CallMessage.Hangup, from: String, device: Int) {
        val id = hangup.id ?: return
        val type = when (hangup.type) {
            CallMessage.Hangup.Type.HANGUP_ACCEPTED -> CallManager.HangupType.ACCEPTED
            CallMessage.Hangup.Type.HANGUP_DECLINED -> CallManager.HangupType.DECLINED
            CallMessage.Hangup.Type.HANGUP_BUSY -> CallManager.HangupType.BUSY
            CallMessage.Hangup.Type.HANGUP_NEED_PERMISSION -> CallManager.HangupType.NEED_PERMISSION
            else -> CallManager.HangupType.NORMAL
        }
        manager?.receivedHangup(CallId(id), Peer(from), device, type, hangup.deviceId ?: 0)
    }

    private fun receivedBusy(busy: CallMessage.Busy, from: String, device: Int) {
        val id = busy.id ?: return
        manager?.receivedBusy(CallId(id), Peer(from), device)
    }

    // --- What the screens do ------------------------------------------------------------------

    /**
     * Upstream's `handleAcceptCall` then `handleAudioReadyForAccept`: the audio is put into
     * call mode first, so the first words are not lost to a device still set up for media.
     */
    /**
     * Upstream's `handleOutgoingCall` and `OutgoingCallActionProcessor.handleStartOutgoingCall`:
     * the audio goes into call mode and the ringback starts at once, and RingRTC is asked to
     * start the call. It answers with [onStartCall], which fetches the relays and proceeds; the
     * offer itself leaves through [onSendOffer].
     */
    override fun canCall(peer: String): Boolean =
        !SignalNetworkConfig.proxyOn() &&
            runCatching { UUID.fromString(peer) }.isSuccess && peer != store.selfAciOrNull()

    override fun call(peer: String) = worker.execute {
        if (active != null) return@execute
        // See [receivedOffer]: a call cannot go through the proxy. The button is gone too.
        if (SignalNetworkConfig.proxyOn()) return@execute
        val m = managerOrNull() ?: return@execute
        val remote = Peer(peer)
        val call = Active(remote, CallId(0), 0, false, System.currentTimeMillis(), outgoing = true)
        call.accepted = true
        active = call
        // Call mode first, so the first state the screen sees already knows where the call
        // is heard -- Speaker and Mute are there from the start, as in Signal.
        audio.start()
        publishCurrent(call)
        ringback.start(Ringback.Tone.RINGING)
        try {
            m.call(remote, CallManager.CallMediaType.AUDIO_CALL, store.deviceId())
        } catch (e: CallException) {
            fail("could not start the call", e)
        }
    }

    override fun accept() = worker.execute {
        val call = active ?: return@execute
        if (call.accepted || call.ended) return@execute
        call.accepted = true
        audio.start()
        publishCurrent(call)
        try {
            manager?.acceptCall(call.callId)
        } catch (e: CallException) {
            fail("accept failed", e)
        }
    }

    /** Upstream's `handleDenyCall`: a hangup while it is still ringing. */
    override fun decline() = worker.execute {
        val call = active ?: return@execute
        if (call.accepted || call.ended) return@execute
        settle(call, CallOutcome.DECLINED)
        tellOwnDevices(call, accepted = false)
        try {
            manager?.hangup()
        } catch (e: CallException) {
            fail("decline failed", e)
        }
    }

    override fun hangUp() = worker.execute {
        val call = active ?: return@execute
        try {
            manager?.hangup()
        } catch (e: CallException) {
            fail("hangup failed", e)
        }
    }

    /**
     * Upstream's split: before the call connects a mute is only remembered
     * (`ActiveCallActionProcessorDelegate.handleSetMuteAudio` records `isMicrophoneEnabled`),
     * and connecting applies it (`CallSetupActionProcessorDelegate.handleCallConnected` ->
     * `setAudioEnable(isMicrophoneEnabled)`); once connected it goes to RingRTC at once
     * (`ConnectedCallActionProcessor`). Enabling the track before then would undo RingRTC's
     * own "disabled until connected".
     */
    override fun setMuted(muted: Boolean) = worker.execute {
        val call = active ?: return@execute
        if (call.ended) return@execute
        call.muted = muted
        if (call.connectedAt > 0) runCatching { manager?.setAudioEnable(!muted) }
        publishCurrent(call)
    }

    override fun selectOutput(output: com.wanderwildwood.kotozute.repository.AudioOutput) {
        audio.select(output)
    }

    /**
     * The call as it stands, with its mute and output. Nothing while it is still ringing here
     * or once it is over: those screens show neither.
     */
    private fun publishCurrent(call: Active) {
        when (CallPhase.of(call.outgoing, call.accepted, call.connectedAt > 0, call.ended)) {
            CallPhase.CONNECTED -> publish(
                SignalCallState.Connected(
                    call.peer.aci, call.connectedAt, call.muted, audio.output, audio.outputs, call.reconnecting
                )
            )
            CallPhase.CALLING -> publish(
                SignalCallState.Calling(call.peer.aci, call.remoteRinging, call.muted, audio.output, audio.outputs)
            )
            CallPhase.CONNECTING -> publish(
                SignalCallState.Connecting(call.peer.aci, call.muted, audio.output, audio.outputs)
            )
            CallPhase.NONE -> Unit
        }
    }

    /** Which state [publishCurrent] draws; apart so it can be tested without RingRTC. */
    internal enum class CallPhase {
        NONE, CALLING, CONNECTING, CONNECTED;

        companion object {
            fun of(outgoing: Boolean, accepted: Boolean, connected: Boolean, ended: Boolean): CallPhase = when {
                ended -> NONE
                connected -> CONNECTED
                outgoing -> CALLING
                accepted -> CONNECTING
                else -> NONE
            }
        }
    }

    // --- RingRTC's callbacks ------------------------------------------------------------------

    override fun onStartCall(remote: Remote?, callId: CallId, isOutgoing: Boolean, callMediaType: CallManager.CallMediaType?) {
        worker.execute {
            val peer = remote as? Peer ?: return@execute
            val call = active
            if (call == null || !call.peer.recipientEquals(peer)) {
                Timber.w("signal calls: start for a call not in hand; dropping it")
                runCatching { manager?.drop(callId) }
                return@execute
            }
            call.callId = callId
            fetchRelaysThenProceed(call)
        }
    }

    /** Upstream's `retrieveTurnServers` then `IncomingCallActionProcessor.proceed`. */
    private fun fetchRelaysThenProceed(call: Active) = io.execute {
        // Anything that goes wrong reaching the servers ends this call, not the app. Upstream
        // catches the fetch's failure and treats it as a setup failure (`retrieveTurnServers`
        // -> `handleSetupFailure`); here it was uncaught on this thread, and a call placed from
        // a phone whose account was gone -- the connection has no credentials to open with --
        // took the whole app down with it.
        val servers = try {
            store.turnServers()
        } catch (t: Throwable) {
            Timber.w(t, "signal calls: could not reach the relay servers")
            null
        }
        worker.execute {
            if (call.ended || active !== call) return@execute
            if (servers == null) {
                fail("no relay servers", null)
                return@execute
            }
            val ice = iceServersOf(servers)
            try {
                manager?.proceed(
                    call.callId,
                    NoVideo,
                    NoVideo,
                    NoCamera,
                    ice,
                    // Always through Signal's relays, never peer to peer. Upstream relays for
                    // anybody the account has not shared its profile with; relaying for
                    // everybody means nobody on a call learns this phone's IP address.
                    true,
                    CallManager.DataMode.NORMAL,
                    null,
                    VideoConfig(),
                    null,
                    // Upstream's `android.calling.audioAdaptation`, off unless Signal turns it on.
                    false,
                    false,
                    null
                )
            } catch (e: CallException) {
                fail("proceed failed", e)
            }
        }
    }

    override fun onCallEvent(remote: Remote?, event: CallManager.CallEvent) {
        worker.execute {
            val call = active ?: return@execute
            if (remote !is Peer || !call.peer.recipientEquals(remote)) return@execute
            Timber.i("signal calls: event %s", event)
            when (event) {
                CallManager.CallEvent.LOCAL_RINGING -> publish(SignalCallState.Ringing(call.peer.aci, call.video))
                CallManager.CallEvent.REMOTE_RINGING -> { call.remoteRinging = true; publishCurrent(call) }
                CallManager.CallEvent.LOCAL_CONNECTED, CallManager.CallEvent.REMOTE_CONNECTED -> {
                    if (call.connectedAt == 0L) {
                        call.connectedAt = System.currentTimeMillis()
                        ringback.stop()
                        settle(call, if (call.outgoing) CallOutcome.PLACED else CallOutcome.ANSWERED)
                        tellOwnDevices(call, accepted = true)
                        // ⚠ RingRTC creates the outgoing audio track disabled, and nothing is
                        // sent until the app enables it -- upstream does it here, in
                        // `CallSetupActionProcessorDelegate.handleCallConnected`. Without it the
                        // microphone records and the other end hears silence. Video is set off
                        // in the same breath, as upstream does, and never turned on.
                        try {
                            manager?.setAudioEnable(!call.muted)
                            manager?.setVideoEnable(false, false)
                        } catch (e: CallException) {
                            fail("could not turn the audio on", e)
                            return@execute
                        }
                    }
                    call.reconnecting = false
                    publishCurrent(call)
                }
                CallManager.CallEvent.RECONNECTING -> { call.reconnecting = true; publishCurrent(call) }
                CallManager.CallEvent.RECONNECTED -> { call.reconnecting = false; publishCurrent(call) }
                CallManager.CallEvent.RECEIVED_OFFER_EXPIRED -> {
                    settle(call, CallOutcome.MISSED)
                    end(call, EndReason.TIMED_OUT)
                }
                CallManager.CallEvent.RECEIVED_OFFER_WHILE_ACTIVE,
                CallManager.CallEvent.RECEIVED_OFFER_WITH_GLARE -> {
                    // RingRTC has already answered busy. The call in hand is untouched.
                }
                CallManager.CallEvent.GLARE_HANDLING_FAILURE -> fail("glare", null)
                else -> {}
            }
        }
    }

    override fun onCallEnded(remote: Remote?, reason: CallManager.CallEndReason, summary: CallSummary) {
        worker.execute {
            val call = active ?: return@execute
            if (remote !is Peer || !call.peer.recipientEquals(remote)) return@execute
            Timber.i("signal calls: ended, %s", reason)
            val why = when (reason) {
                CallManager.CallEndReason.LOCAL_HANGUP -> if (call.accepted) EndReason.HUNG_UP else EndReason.DECLINED
                CallManager.CallEndReason.REMOTE_HANGUP -> EndReason.THEY_HUNG_UP
                CallManager.CallEndReason.REMOTE_HANGUP_ACCEPTED -> EndReason.ANSWERED_ELSEWHERE
                CallManager.CallEndReason.REMOTE_HANGUP_DECLINED -> EndReason.DECLINED_ELSEWHERE
                CallManager.CallEndReason.REMOTE_HANGUP_BUSY,
                CallManager.CallEndReason.REMOTE_BUSY -> EndReason.BUSY
                CallManager.CallEndReason.TIMEOUT -> EndReason.TIMED_OUT
                else -> if (call.accepted) EndReason.FAILED else EndReason.THEY_HUNG_UP
            }
            when (why) {
                EndReason.ANSWERED_ELSEWHERE -> settle(call, CallOutcome.ANSWERED_ELSEWHERE)
                EndReason.DECLINED_ELSEWHERE -> settle(call, CallOutcome.DECLINED_ELSEWHERE)
                else -> when {
                    call.outgoing -> {
                        settle(call, if (call.connectedAt > 0) CallOutcome.PLACED else CallOutcome.PLACED_UNANSWERED)
                        // Upstream's `markNotAccepted`: an outgoing call that ended unanswered.
                        if (call.connectedAt == 0L) tellOwnDevices(call, accepted = false)
                    }
                    !call.accepted -> settle(call, CallOutcome.MISSED)
                }
            }
            end(call, why)
            // Upstream plays the busy tone when the other end is on another call. After [end],
            // which stops the ringback.
            if (why == EndReason.BUSY && call.outgoing) ringback.busy()
        }
    }

    override fun onCallConcluded(remote: Remote?) {
        worker.execute {
            val call = active ?: return@execute
            if (remote !is Peer || !call.peer.recipientEquals(remote)) return@execute
            active = null
            audio.stop()
            publish(SignalCallState.Idle)
        }
    }

    // --- Call messages out --------------------------------------------------------------------

    override fun onSendOffer(callId: CallId, remote: Remote?, remoteDevice: Int, broadcast: Boolean, opaque: ByteArray, callMediaType: CallManager.CallMediaType) {
        val peer = remote as? Peer ?: return
        val type = if (callMediaType == CallManager.CallMediaType.VIDEO_CALL) OfferMessage.Type.VIDEO_CALL else OfferMessage.Type.AUDIO_CALL
        send(peer, callId, SignalServiceCallMessage.forOffer(OfferMessage(callId.longValue(), type, opaque), destination(broadcast, remoteDevice)))
    }

    override fun onSendAnswer(callId: CallId, remote: Remote?, remoteDevice: Int, broadcast: Boolean, opaque: ByteArray) {
        val peer = remote as? Peer ?: return
        send(peer, callId, SignalServiceCallMessage.forAnswer(AnswerMessage(callId.longValue(), opaque), destination(broadcast, remoteDevice)))
    }

    override fun onSendIceCandidates(callId: CallId, remote: Remote?, remoteDevice: Int, broadcast: Boolean, candidates: List<ByteArray>) {
        val peer = remote as? Peer ?: return
        val updates = candidates.map { IceUpdateMessage(callId.longValue(), it) }
        send(peer, callId, SignalServiceCallMessage.forIceUpdates(updates, destination(broadcast, remoteDevice)))
    }

    override fun onSendHangup(callId: CallId, remote: Remote?, remoteDevice: Int, broadcast: Boolean, hangupType: CallManager.HangupType, deviceId: Int) {
        val peer = remote as? Peer ?: return
        val type = when (hangupType) {
            CallManager.HangupType.ACCEPTED -> HangupMessage.Type.ACCEPTED
            CallManager.HangupType.DECLINED -> HangupMessage.Type.DECLINED
            CallManager.HangupType.BUSY -> HangupMessage.Type.BUSY
            CallManager.HangupType.NEED_PERMISSION -> HangupMessage.Type.NEED_PERMISSION
            else -> HangupMessage.Type.NORMAL
        }
        send(peer, callId, SignalServiceCallMessage.forHangup(HangupMessage(callId.longValue(), type, deviceId), destination(broadcast, remoteDevice)))
    }

    override fun onSendBusy(callId: CallId, remote: Remote?, remoteDevice: Int, broadcast: Boolean) {
        val peer = remote as? Peer ?: return
        send(peer, callId, SignalServiceCallMessage.forBusy(BusyMessage(callId.longValue()), destination(broadcast, remoteDevice)))
    }

    /** Upstream: to every device when broadcasting, otherwise to the one the call is with. */
    private fun destination(broadcast: Boolean, remoteDevice: Int): Int? = if (broadcast) null else remoteDevice

    /** Upstream's `sendCallMessage`, then `handleMessageSentSuccess` or `handleMessageSentError`. */
    private fun send(peer: Peer, callId: CallId, message: SignalServiceCallMessage) = io.execute {
        // Opening the connection is outside the sender's own catch, so a failure there is a
        // failed send, as upstream's `handleMessageSentError`, rather than an uncaught throw.
        val result = try {
            store.sendCallMessage(peer.aci, message)
        } catch (t: Throwable) {
            Timber.w(t, "signal calls: could not send a call message")
            SignalSender.CallSend.NETWORK
        }
        worker.execute {
            try {
                if (result == SignalSender.CallSend.SENT) manager?.messageSent(callId)
                else manager?.messageSendFailure(callId)
            } catch (e: CallException) {
                Timber.w(e, "signal calls: could not report a send to RingRTC")
            }
        }
    }

    // Group calls, call links and their HTTP requests are not part of this.
    override fun onSendCallMessage(recipient: UUID, message: ByteArray, urgency: CallManager.CallMessageUrgency) {}
    override fun onSendCallMessageToGroup(groupId: ByteArray, message: ByteArray, urgency: CallManager.CallMessageUrgency, overrideRecipients: List<UUID>) {}
    override fun onSendCallMessageToAdhocGroup(message: ByteArray, urgency: CallManager.CallMessageUrgency, expiration: java.time.Instant, recipientsToEndorsements: Map<UUID, ByteArray>) {}
    override fun onSendHttpRequest(requestId: Long, url: String, method: CallManager.HttpMethod, headers: List<HttpHeader>?, body: ByteArray?) {
        runCatching { manager?.httpRequestFailed(requestId) }
    }
    override fun onGroupCallRingUpdate(groupId: ByteArray, ringId: Long, sender: UUID, update: CallManager.RingUpdate) {}
    override fun onNetworkRouteChanged(remote: Remote?, networkRoute: NetworkRoute) {}
    override fun onAudioLevels(remote: Remote?, capturedLevel: Int, receivedLevel: Int) {}
    override fun onLowBandwidthForVideo(remote: Remote?, recovered: Boolean) {}

    // --- Endings ------------------------------------------------------------------------------

    /** Writes how the call went, once. The receiver's own bookkeeping for the offer is cleared. */
    private val settled = mutableSetOf<Long>()

    private fun settle(call: Active, outcome: CallOutcome) {
        val id = call.callId.longValue()
        if (!settled.add(id)) return
        store.forgetRingingCall(id)
        runCatching { record(call.peer.aci, id, call.offeredAt, call.video, outcome) }
            .onFailure { Timber.w(it, "signal calls: could not record the call") }
    }

    /**
     * Our other devices, told how this call went here -- upstream sends the same two events,
     * accepted when a call connects and not accepted when it is declined here or an outgoing
     * one ends unanswered. Missed calls are not sent: every device saw those ring for itself.
     */
    private fun tellOwnDevices(call: Active, accepted: Boolean) {
        val id = call.callId.longValue()
        io.execute {
            runCatching { store.sendCallEvent(call.peer.aci, id, call.outgoing, call.video, accepted) }
                .onFailure { Timber.w(it, "signal calls: call event sync failed") }
        }
    }

    private fun end(call: Active, why: EndReason) {
        if (call.ended) return
        call.ended = true
        ringback.stop()
        audio.stop()
        publish(SignalCallState.Ended(call.peer.aci, why))
    }

    private fun fail(what: String, e: Throwable?) {
        Timber.w(e, "signal calls: %s", what)
        val call = active ?: return
        runCatching { manager?.hangup() }
        end(call, EndReason.FAILED)
        runCatching { manager?.reset() }
        active = null
        publish(SignalCallState.Idle)
    }

    // --- Audio --------------------------------------------------------------------------------

    private val ringback = Ringback(context)

    /** Where the call is heard. See [CallAudio]. A change of output redraws the call. */
    private val audio = CallAudio(context) {
        worker.execute { active?.let { publishCurrent(it) } }
    }

    /**
     * RingRTC's defaults with upstream's overrides (`AudioDeviceConfig.applyOverrides`): the
     * software echo canceller and noise suppressor stand in when the phone has none of its own.
     */
    private fun audioConfig(): AudioConfig = AudioConfig().apply {
        if (!AcousticEchoCanceler.isAvailable()) useSoftwareAec = true
        if (!NoiseSuppressor.isAvailable()) useSoftwareNs = true
        if (useInputLowLatency &&
            !context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUDIO_LOW_LATENCY)
        ) {
            useInputLowLatency = false
        }
    }

    private companion object {
        /** Upstream's `WebRtcUtil.getPublicKeyBytes`: the key without its type byte. */
        fun publicKeyBytes(serialized: ByteArray): ByteArray? =
            runCatching { ECPublicKey(serialized).publicKeyBytes }.getOrNull()

        /** Upstream's `mapToIceServers`: the IP forms first, each with the hostname for TLS. */
        fun iceServersOf(infos: List<TurnServerInfo>): List<PeerConnection.IceServer> {
            val out = ArrayList<PeerConnection.IceServer>()
            infos.forEach { info ->
                info.urlsWithIps?.forEach { url ->
                    out += PeerConnection.IceServer.builder(url)
                        .setUsername(info.username)
                        .setPassword(info.password)
                        .setHostname(info.hostname)
                        .createIceServer()
                }
                info.urls?.forEach { url ->
                    out += PeerConnection.IceServer.builder(url)
                        .setUsername(info.username)
                        .setPassword(info.password)
                        .createIceServer()
                }
            }
            return out
        }

        /** No video goes anywhere on a voice call; RingRTC still wants somewhere to send it. */
        val NoVideo = VideoSink { }

        /**
         * A camera that is never opened.
         *
         * ⚠ It has to say it has a capturer. RingRTC adds a video track only when it does
         * (`CallContext`), and a Signal offer always carries a video section, even for a voice
         * call -- so an answer without one has its m-lines out of order and WebRTC rejects it
         * ("The order of m-lines in answer doesn't match order in offer"), ending the call as
         * an internal failure before it rings. The track is created disabled and nothing ever
         * enables it or starts a capturer, so no camera is touched and no video is sent.
         */
        val NoCamera = object : CameraControl {
            override fun hasCapturer(): Boolean = true
            override fun initCapturer(observer: CapturerObserver) {}
            override fun setEnabled(enable: Boolean) {}
            override fun flip() {}
            override fun setOrientation(orientation: Int?) {}
        }
    }

    /**
     * RingRTC's warnings and errors, into our log. Not its information lines: it writes several
     * hundred a call -- every ICE candidate, every state change -- and on a phone that pushed
     * everything else out of the log within a minute, including the lines that would explain
     * what went wrong. Our own "signal calls:" lines say where a call got to.
     */
    private object RingRtcLogger : org.signal.ringrtc.Log.Logger {
        override fun v(tag: String?, message: String?, t: Throwable?) {}
        override fun d(tag: String?, message: String?, t: Throwable?) {}
        override fun i(tag: String?, message: String?, t: Throwable?) {}
        override fun w(tag: String?, message: String?, t: Throwable?) { Timber.tag("RingRTC").w(t, message) }
        override fun e(tag: String?, message: String?, t: Throwable?) { Timber.tag("RingRTC").e(t, message) }
    }
}
