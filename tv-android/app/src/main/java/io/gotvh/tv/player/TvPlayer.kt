package io.gotvh.tv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import io.gotvh.tv.data.Channel
import io.gotvh.tv.data.TvhClient
import io.gotvh.tv.htsp.HtspChannels
import io.gotvh.tv.htsp.HtspException
import io.gotvh.tv.htsp.HtspSubscription
import java.util.concurrent.Executors

/**
 * Playback with Media3 (ExoPlayer).
 *
 * Live TV goes over HTSP (Tvheadend's own protocol, as Kodi uses) so it can be paused and rewound:
 * Tvheadend keeps the channel in its timeshift buffer, under its own timeshift settings. If HTSP
 * isn't available (port closed, account without HTSP rights), live TV falls back to the plain HTTP
 * stream, which plays but can't pause. If this TV can't decode a channel, it moves on to a
 * converting HTTP profile (H.264). Dolby AC-3 is decoded in software (FFmpeg) when needed.
 *
 * Recordings: the file from Tvheadend's /dvrfile, with seeking. A recording still in progress is
 * followed as it grows (the player reloads it when it nears the end of what's been recorded).
 */
@androidx.annotation.OptIn(UnstableApi::class)
class TvPlayer(context: Context) {

    val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(
            DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true)
                // The TV's own decoders first; FFmpeg (AC-3, E-AC-3, MP2…) only when it has none.
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON),
        )
        .build()

    /** A message for the viewer while something is wrong (null when playing normally). */
    var status by mutableStateOf<String?>(null)
        private set

    /** Sound off (split screen: only the highlighted picture is heard). */
    var muted: Boolean = false
        set(value) {
            field = value
            exo.volume = if (value) 0f else 1f
        }

    /** Closed captions are switched on (see [showCaptions]). */
    var captions by mutableStateOf(false)
        private set

    /**
     * Closed captions on or off, for live TV and recordings alike. Captions are a text track
     * without a language (CEA-608 inside the video), so "undetermined" has to be allowed.
     */
    fun showCaptions(on: Boolean) {
        captions = on
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on)
            .setSelectUndeterminedTextLanguage(true)
            .setPreferredTextLanguage(java.util.Locale.getDefault().language)
            .build()
    }

    /** The last few playback problems, newest first (shown in Settings, to read at leisure). */
    var problems by mutableStateOf<List<String>>(emptyList())
        private set

    private fun noteProblem(text: String) {
        val time = java.text.SimpleDateFormat("h:mm:ss a", java.util.Locale.US).format(java.util.Date())
        problems = (listOf("$time  $text") + problems).take(5)
    }

    /** A decoder message stays readable until then, even once playing again. */
    private var holdStatusUntil = 0L

    /** True from tuning until the first picture. */
    var tuning by mutableStateOf(false)
        private set

    /** Set while a recording (not live TV) is playing: its DVR uuid. */
    var recordingUuid by mutableStateOf<String?>(null)
        private set

    /** Playback reached the end of a recording. */
    var ended by mutableStateOf(false)
        private set

    /** The recording playing is still being recorded (its end keeps moving). */
    var growing by mutableStateOf(false)
        private set

    /** Live TV is paused (Tvheadend keeps recording into its timeshift buffer). */
    var paused by mutableStateOf(false)
        private set

    /** Why live TV can't be paused right now (null when it can, or when nothing is playing). */
    var pauseUnavailable by mutableStateOf<String?>(null)
        private set

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "tvplayer-io").apply { isDaemon = true } }
    private val htsp = HtspChannels()
    private var client: TvhClient? = null
    private var channel: Channel? = null
    private var profiles: List<String> = listOf("pass")
    private var profileIndex = 0
    private var retries = 0
    private var subscription: HtspSubscription? = null
    /** Live TV over HTTP (no pause): HTSP wasn't available, or this TV needs a converting profile. */
    private var httpLive = false
    /** The viewer paused or rewound live TV on purpose: staying behind live is what they asked for. */
    private var shiftedOnPurpose = false
    private var lastCatchUpAt = 0L
    private var playToken = 0
    private var growingStopSec = 0L
    private var lastGrowDurationMs = -1L

    init {
        exo.playWhenReady = true
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    tuning = false
                    retries = 0
                    if (profileIndex == 0 && System.currentTimeMillis() > holdStatusUntil) status = null
                }
                if (state == Player.STATE_ENDED) {
                    when {
                        recordingUuid != null && growing -> refreshGrowing(force = true)
                        recordingUuid != null -> ended = true
                        channel != null -> retryLive("The channel stopped.")
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) = handleError(error)

            override fun onTracksChanged(tracks: Tracks) {
                if (recordingUuid != null) return
                // Sound or picture this device has no decoder for at all (phones often lack MPEG-2,
                // which antenna channels use): playback raises no error, so try a converting profile.
                val part = when {
                    tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO } && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true) -> "picture"
                    tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO } && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO) -> "sound"
                    else -> return
                }
                if (nextProfile()) {
                    val notice = "This device can't play this channel's $part, so Tvheadend is converting it (${profiles[profileIndex]})."
                    status = notice
                    startHttpLive()
                    // Long enough to read, then off the picture (unless something newer is showing).
                    later(8_000) { if (status == notice) status = null }
                }
            }
        })
        tick()
    }

    // ------------------------------------------------------------------ live TV

    /** Live TV. */
    fun play(client: TvhClient, channel: Channel, profiles: List<String>) {
        clearTrick()
        stopSubscription()
        main.removeCallbacksAndMessages(TOKEN)
        this.client = client
        this.channel = channel
        this.profiles = profiles.ifEmpty { listOf("pass") }
        recordingUuid = null
        growing = false
        ended = false
        paused = false
        profileIndex = 0
        retries = 0
        status = null
        httpLive = false
        startLive()
    }

    val isLive: Boolean get() = recordingUuid == null && channel != null

    private fun startLive() {
        val c = client ?: return
        val ch = channel ?: return
        val token = ++playToken
        tuning = true
        exo.stop()
        io.execute {
            // HTSP first (pausable); the HTTP stream if it isn't available.
            val result = runCatching { htsp.channelId(c, ch) }
            main.post {
                if (token != playToken) return@post
                val id = result.getOrNull()
                if (id != null) {
                    pauseUnavailable = null
                    startHtsp(id)
                } else {
                    pauseUnavailable = (result.exceptionOrNull()?.message ?: "Tvheadend's HTSP connection isn't available") +
                        " — playing without pause."
                    startHttpLive()
                }
            }
        }
    }

    private fun startHtsp(channelId: Long) {
        val conn = htsp.connection ?: return startHttpLive()
        stopSubscription()
        shiftedOnPurpose = false
        // Away from home: ask Tvheadend for the smaller, converted stream (first in the list).
        val profile = client?.convertProfile
        val sub = HtspSubscription(conn, channelId, profile = profile, timeshiftSeconds = TIMESHIFT_SECONDS)
        subscription = sub
        httpLive = false
        val source = ProgressiveMediaSource.Factory({ HtspDataSource(sub) }, ExtractorsFactory { arrayOf<Extractor>(HtspExtractor()) })
            .createMediaSource(MediaItem.fromUri("htsp://channel/$channelId"))
        exo.setMediaSource(source)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun startHttpLive() {
        val c = client ?: return
        val ch = channel ?: return
        stopSubscription()
        httpLive = true
        paused = false
        tuning = true
        exo.setMediaSource(httpSource(c, c.streamUrl(ch.uuid, profiles[profileIndex])))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun stopSubscription() {
        val sub = subscription ?: return
        subscription = null
        io.execute { sub.unsubscribe() }
    }

    /** Pausing works when live TV comes over HTSP and Tvheadend granted a timeshift buffer. */
    val canPause: Boolean get() = isLive && !httpLive && (subscription?.timeshiftAvailable ?: 0) > 0

    fun togglePause() = if (paused) resumeLive() else pauseLive()

    fun pauseLive() {
        val sub = subscription ?: return
        if (!canPause) {
            status = pauseUnavailable ?: "Tvheadend has no timeshift buffer for this channel, so it can't pause."
            later(4000) { if (!tuning) status = null }
            return
        }
        sub.speed(0)
        exo.playWhenReady = false
        paused = true
        shiftedOnPurpose = true
    }

    fun resumeLive() {
        subscription?.speed(100)
        exo.playWhenReady = true
        paused = false
    }

    /** Stream time of the live edge, ms (−1 if unknown). */
    private fun liveEdgeMs(): Long {
        val sub = subscription ?: return -1
        val edge = sub.liveEdgeMs()
        return if (edge >= 0) edge else exo.bufferedPosition
    }

    /** How far behind live the picture is, ms (0 at live). */
    val behindLiveMs: Long
        get() {
            if (!canPause) return 0
            val edge = liveEdgeMs()
            return if (edge < 0) 0 else (edge - exo.currentPosition).coerceAtLeast(0)
        }

    /** How much can be rewound right now, ms (what's in Tvheadend's timeshift buffer). */
    val liveBufferMs: Long
        get() {
            val sub = subscription ?: return 0
            if (!canPause) return 0
            val edge = liveEdgeMs()
            return if (edge < 0) 0 else (edge - sub.bufferStartUs / 1000).coerceAtLeast(0)
        }

    val isBehindLive: Boolean get() = behindLiveMs > LIVE_SLACK_MS

    /** Rewind (negative) or go forward in live TV. Forward past live just goes live. */
    fun seekLive(deltaMs: Long) {
        val sub = subscription ?: return
        if (!canPause) {
            pauseLive() // explains why not
            return
        }
        val edge = liveEdgeMs()
        val earliest = sub.bufferStartUs / 1000 + 2000
        val target = exo.currentPosition + deltaMs
        if (edge >= 0 && target >= edge - LIVE_SLACK_MS) return goLive()
        shiftedOnPurpose = true
        exo.seekTo(target.coerceAtLeast(earliest))
    }

    /** Back to the live picture. */
    fun goLive() {
        if (!canPause) return
        shiftedOnPurpose = false
        val edge = liveEdgeMs()
        if (edge >= 0) exo.seekTo((edge - 1500).coerceAtLeast(0))
        if (paused) resumeLive()
    }

    // ------------------------------------------------------------------ fast-forward / rewind

    /**
     * Fast-forward (2…32) or rewind (−2…−32), 0 when off. Recordings at 2× really play at double
     * speed (sound off); everything else steps: twice a second, jump ahead (or back) by speed × ½ s
     * to the nearest keyframe and show that picture, like a TiVo. OK ([trickPlay]) plays from there,
     * Back ([trickCancel]) returns to where it started. Live TV can only go forward up to live.
     */
    var trickSpeed by mutableStateOf(0)
        private set
    /** Where the fast-forward has reached, ms (the picture may lag a step behind). */
    var trickPositionMs by mutableStateOf(0L)
        private set
    private var trickOriginMs = 0L
    private var trickWasPlaying = true

    /** Whether there's anywhere to go: a recording, or live TV that can be paused (and, forward, is behind live). */
    fun canTrick(forward: Boolean): Boolean = when {
        recordingUuid != null -> exo.duration > 0 || growing
        isLive -> canPause && (!forward || isBehindLive)
        else -> false
    }

    /** Hold Left/Right: start rewinding / fast-forwarding at 2×. */
    fun trickStart(forward: Boolean) {
        if (trickSpeed != 0 || !canTrick(forward)) return
        trickOriginMs = exo.currentPosition
        trickPositionMs = trickOriginMs
        if (isLive) shiftedOnPurpose = true
        trickWasPlaying = exo.playWhenReady && !paused
        if (isLive && paused) {
            // Tvheadend has to keep sending for the pictures to show.
            subscription?.speed(100)
            paused = false
        }
        exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        changeTrickSpeed(if (forward) 2 else -2)
        trickStep()
    }

    /** Right while fast-forwarding: one step faster (rewind slows, then turns into fast-forward). */
    fun trickFaster() = trickLadder(+1)
    /** Left while fast-forwarding: one step slower (fast-forward slows, then turns into rewind). */
    fun trickSlower() = trickLadder(-1)

    private fun trickLadder(dir: Int) {
        if (trickSpeed == 0) return
        val i = TRICK_SPEEDS.indexOf(trickSpeed)
        val next = TRICK_SPEEDS.getOrNull(i + dir) ?: return
        if (next > 0 && isLive && !isBehindLive) return
        changeTrickSpeed(next)
    }

    private fun changeTrickSpeed(speed: Int) {
        if (trickSpeed == 2 && recordingUuid != null) trickPositionMs = exo.currentPosition // leaving real 2×
        trickSpeed = speed
        val smooth = speed == 2 && recordingUuid != null
        exo.playbackParameters = androidx.media3.common.PlaybackParameters(if (smooth) 2f else 1f)
        exo.volume = if (smooth || muted) 0f else 1f
        exo.playWhenReady = smooth
    }

    /** Twice a second while fast-forwarding: move on, and show the picture there. */
    private fun trickStep() {
        later(TRICK_STEP_MS) {
            if (trickSpeed == 0) return@later
            if (trickSpeed == 2 && recordingUuid != null) {
                trickPositionMs = exo.currentPosition
                if (exo.playbackState == Player.STATE_ENDED && !growing) return@later trickPlay()
            } else {
                val (lo, hi) = trickBounds()
                val target = trickPositionMs + trickSpeed * TRICK_STEP_MS
                when {
                    target >= hi -> {
                        // Reached the end: live TV goes live; a recording plays its last seconds.
                        if (isLive) { clearTrick(); goLive(); exo.playWhenReady = true; return@later }
                        trickPositionMs = hi
                        return@later trickPlay()
                    }
                    target <= lo -> {
                        trickPositionMs = lo
                        return@later trickPlay()
                    }
                    else -> trickPositionMs = target
                }
                // Don't pile up seeks: wait for the last picture before asking for the next.
                if (exo.playbackState != Player.STATE_BUFFERING) exo.seekTo(trickPositionMs)
            }
            trickStep()
        }
    }

    /** The range fast-forward / rewind may move in, ms. */
    private fun trickBounds(): Pair<Long, Long> {
        if (isLive) {
            val sub = subscription
            val earliest = (sub?.bufferStartUs ?: 0) / 1000 + 2000
            val edge = liveEdgeMs()
            return earliest to (if (edge >= 0) edge - LIVE_SLACK_MS else Long.MAX_VALUE)
        }
        val d = exo.duration
        return 0L to (if (d > 0) (d - 5000).coerceAtLeast(0) else Long.MAX_VALUE)
    }

    /** OK: play from here. */
    fun trickPlay() {
        if (trickSpeed == 0) return
        val pos = if (trickSpeed == 2 && recordingUuid != null) exo.currentPosition else trickPositionMs
        clearTrick()
        exo.seekTo(pos)
        exo.playWhenReady = true
    }

    /** Back: return to where fast-forwarding started, as it was (playing or paused). */
    fun trickCancel() {
        if (trickSpeed == 0) return
        clearTrick()
        exo.seekTo(trickOriginMs)
        exo.playWhenReady = true
        if (!trickWasPlaying && isLive) pauseLive() else if (!trickWasPlaying) exo.playWhenReady = false
    }

    private fun clearTrick() {
        if (trickSpeed == 0) return
        trickSpeed = 0
        exo.playbackParameters = androidx.media3.common.PlaybackParameters(1f)
        exo.volume = if (muted) 0f else 1f
        exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT)
    }

    // ------------------------------------------------------------------ recordings

    /**
     * A recording, from [startMs] (0 = the beginning). [recordingUntilSec]: while the recording is
     * still being made, when it's due to end (Unix seconds), else 0.
     */
    fun playRecording(client: TvhClient, uuid: String, startMs: Long, recordingUntilSec: Long = 0) {
        clearTrick()
        main.removeCallbacksAndMessages(TOKEN)
        stopSubscription()
        playToken++
        this.client = client
        channel = null
        httpLive = false
        paused = false
        recordingUuid = uuid
        ended = false
        retries = 0
        status = null
        growingStopSec = recordingUntilSec
        growing = recordingUntilSec > 0
        lastGrowDurationMs = -1
        recordingOriginal = false
        startRecording(client, uuid, startMs)
    }

    private fun startRecording(client: TvhClient, uuid: String, startMs: Long) {
        tuning = true
        exo.setMediaSource(recordingSource(client, uuid), startMs.coerceAtLeast(0))
        exo.prepare()
        exo.play()
    }

    /**
     * A recording in progress only has what's been recorded so far. Near the end of that, reload it
     * (keeping the position) to pick up what's been added since.
     */
    private fun refreshGrowing(force: Boolean) {
        val c = client ?: return
        val uuid = recordingUuid ?: return
        if (!growing) return
        val dur = exo.duration
        val pos = exo.currentPosition
        val nearEnd = dur != C.TIME_UNSET && dur > 0 && pos > dur - 20_000
        if (!force && !nearEnd) return
        val nowSec = System.currentTimeMillis() / 1000
        // Finished recording (past its end, or nothing new since the last reload): play it out as is.
        if (nowSec > growingStopSec + 120 || (lastGrowDurationMs >= 0 && dur <= lastGrowDurationMs + 1000 && force)) {
            growing = false
            if (force) ended = true
            return
        }
        lastGrowDurationMs = dur
        val wasPlaying = exo.playWhenReady
        exo.setMediaSource(recordingSource(c, uuid), pos)
        exo.prepare()
        exo.playWhenReady = wasPlaying
    }

    fun stop() {
        clearTrick()
        main.removeCallbacksAndMessages(TOKEN)
        playToken++
        stopSubscription()
        tuning = false
        paused = false
        exo.stop()
    }

    fun release() {
        stop()
        main.removeCallbacksAndMessages(null)
        exo.release()
        io.execute { htsp.close() }
        io.shutdown()
    }

    /**
     * A recording: the file as recorded, or — away from home while converting — GoTVH's converted
     * version, made piece by piece on the server as it plays (seeking and resume work as usual).
     */
    private fun recordingSource(client: TvhClient, uuid: String) =
        if (client.convertProfile != null && !recordingOriginal)
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(OkHttpDataSource.Factory(client.http))
                .createMediaSource(MediaItem.fromUri(client.convertedRecordingUrl(uuid)))
        else httpSource(client, client.recordingUrl(uuid))

    /** This recording plays as the original file: converting it didn't work (set per recording). */
    private var recordingOriginal = false

    /** Streams and files go through the app's HTTP client, so they carry the same sign-in (Basic or Digest). */
    private fun httpSource(client: TvhClient, url: String) =
        ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(client.http))
            .createMediaSource(MediaItem.fromUri(url))

    private fun nextProfile(): Boolean {
        if (profileIndex >= profiles.size - 1) return false
        profileIndex++
        return true
    }

    /** Every 2 s: follow growing recordings. */
    private fun tick() {
        main.postDelayed({
            if (recordingUuid != null && growing && exo.playbackState == Player.STATE_READY) refreshGrowing(force = false)
            catchUpToLive()
            tick()
        }, 2000)
    }

    /**
     * Live TV drifts behind live: each stall (the picture waits while the buffer refills) costs a few
     * seconds, and the live edge keeps moving, so "behind live" only grows. If the viewer didn't pause
     * or rewind, jump back to live once it's more than [DRIFT_CATCHUP_MS] — at most every 30 s.
     */
    private fun catchUpToLive() {
        if (recordingUuid != null || !isLive || httpLive || paused || shiftedOnPurpose || trickSpeed != 0) return
        if (exo.playbackState != Player.STATE_READY || !canPause) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCatchUpAt < 30_000L || behindLiveMs <= DRIFT_CATCHUP_MS) return
        lastCatchUpAt = now
        goLive()
    }

    /** Run on the main thread after [delayMs]; cancelled by the next play / stop. */
    private fun later(delayMs: Long, action: () -> Unit) {
        androidx.core.os.HandlerCompat.postDelayed(main, action, TOKEN, delayMs)
    }

    private fun retryLive(why: String) {
        if (retries >= 3) {
            status = "$why It didn't come back."
            return
        }
        retries++
        status = "Reconnecting…"
        later(1500L * retries) { if (channel != null && recordingUuid == null) (if (httpLive) startHttpLive() else startLive()) }
    }

    private fun handleError(error: PlaybackException) {
        tuning = false
        val causes = generateSequence(error.cause) { it.cause }.toList()
        val code = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val htspReason = causes.filterIsInstance<HtspException>().firstOrNull()?.message
        val decoderProblem = error.errorCode in setOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )
        val recording = recordingUuid
        // Which decoder failed, and on what: the sound or the picture, and its format.
        val failed = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat
        val part = if (failed?.sampleMimeType?.startsWith("audio") == true) "sound" else "picture"
        val detail = failed?.let { f ->
            listOfNotNull(
                f.sampleMimeType,
                f.codecs,
                if (f.channelCount > 0) "${f.channelCount} ch" else null,
                if (f.sampleRate > 0) "${f.sampleRate} Hz" else null,
                if (f.width > 0) "${f.width}×${f.height}" else null,
            ).joinToString(", ")
        }?.let { " ($it)" } ?: ""
        val away = client?.isAway == true
        noteProblem(
            (if (away) "Away" else "Home") + (if (httpLive) ", plain stream" else ", pausable stream") +
                (client?.convertProfile?.let { ", converting ($it)" } ?: ", original") + ": " +
                (if (decoderProblem) "couldn't decode the $part$detail" else error.errorCodeName) +
                (error.cause?.message?.let { " — ${it.take(160)}" } ?: ""),
        )
        when {
            // Away from home, the converted recording didn't work (converter not running, or not
            // reachable through the away-from-home site): play the original file from the same spot.
            recording != null && client?.convertProfile != null && !recordingOriginal -> {
                val c = client!!
                val pos = exo.currentPosition.coerceAtLeast(0)
                noteProblem("Switched this recording to the original file (the converted version didn't load: ${error.errorCodeName}).")
                recordingOriginal = true
                status = "Couldn't get a converted copy of this recording from your server; playing the original instead."
                holdStatusUntil = System.currentTimeMillis() + 8_000
                later(8_000) { if (!tuning) status = null }
                startRecording(c, recording, pos)
            }
            code == 503 -> status = "No free tuner or stream right now: everything is in use (recordings, other viewers, or the IPTV stream limit)."
            code == 403 -> status = "Tvheadend won't stream this: it's switched off, or this account isn't allowed to watch it."
            code == 404 && recording != null -> status = "Tvheadend can't find this recording's file any more."
            code == 502 -> status = "Nothing is linked to this channel in Tvheadend. The admin app's channel check can relink it."
            code == 401 -> status = "Tvheadend rejected the sign-in. Check it under Settings."
            // Away from home, the converted stream over HTSP didn't decode: the same converted stream
            // over plain HTTP next (not the full-size original), then the other profiles.
            recording == null && decoderProblem && !httpLive && away && client?.convertProfile != null -> {
                // The converted stream didn't decode: the original instead, still with pause.
                noteProblem("Switched to the original stream (converting didn't decode).")
                client?.convertProfile = null
                status = "The converted stream's $part didn't decode on this device; playing the original instead."
                holdStatusUntil = System.currentTimeMillis() + 8_000
                later(8_000) { if (!tuning) status = null }
                startLive()
            }
            recording == null && decoderProblem && !httpLive && away -> {
                profileIndex = 0
                status = "This device couldn't decode the $part$detail. Trying the ${profiles[0]} stream without pause."
                pauseUnavailable = "Playing without pause: this device couldn't decode the $part over the pausable connection$detail."
                holdStatusUntil = System.currentTimeMillis() + 20_000; later(20_000) { if (!tuning) status = null }
                startHttpLive()
            }
            // HTSP live TV this TV can't decode: the converting HTTP profiles (no pause there).
            recording == null && decoderProblem && !httpLive -> {
                if (profiles.size > 1) profileIndex = 1
                status = if (profileIndex > 0) "This device can't decode this channel's $part$detail, so Tvheadend is converting it (${profiles[profileIndex]})." else null
                pauseUnavailable = "This channel needs converting for this device, which plays without pause."
                holdStatusUntil = System.currentTimeMillis() + 20_000; later(20_000) { if (!tuning) status = null }
                startHttpLive()
            }
            recording == null && decoderProblem && nextProfile() -> {
                status = "This device can't decode this channel's $part$detail, so Tvheadend is converting it (${profiles[profileIndex]})."
                holdStatusUntil = System.currentTimeMillis() + 20_000; later(20_000) { if (!tuning) status = null }
                startHttpLive()
            }
            decoderProblem && recording != null -> status = "This device can't decode this recording's $part$detail."
            decoderProblem -> status = "This TV can't decode this channel, and Tvheadend has no converting stream profile. " +
                "Add an H.264 profile in Tvheadend (Configuration → Stream → Stream profiles)."
            htspReason != null && recording == null -> retryLive(describeHtsp(htspReason))
            retries < 3 -> {
                retries++
                status = "Reconnecting…"
                val c = client
                if (recording != null && c != null) {
                    val at = exo.currentPosition
                    later(1500L * retries) { startRecording(c, recording, at) }
                } else {
                    later(1500L * retries) { if (httpLive) startHttpLive() else startLive() }
                }
            }
            else -> status = "Playback stopped and didn't come back (${error.errorCodeName})."
        }
    }

    /** Tvheadend's subscription errors, in plain words. */
    private fun describeHtsp(reason: String): String = when {
        reason.contains("adapter", true) || reason.contains("tuner", true) || reason.contains("input", true) ->
            "No free tuner or stream right now: everything is in use."
        reason.contains("access", true) || reason.contains("permission", true) -> "This account isn't allowed to watch this channel."
        reason.contains("lost", true) -> "Lost the connection to Tvheadend."
        else -> "Tvheadend: $reason."
    }

    companion object {
        private val TOKEN = Any()
        /** Ask for an hour of timeshift; Tvheadend grants up to its own maximum. */
        private const val TIMESHIFT_SECONDS = 3600
        /** Within this much of live counts as live. */
        const val LIVE_SLACK_MS = 8000L
        /** Unintended drift further behind live than this is caught up automatically. */
        private const val DRIFT_CATCHUP_MS = 12_000L
        /** Fast-forward / rewind speeds, slowest rewind … fastest forward. */
        val TRICK_SPEEDS = listOf(-32, -16, -8, -4, -2, 2, 4, 8, 16, 32)
        private const val TRICK_STEP_MS = 500L

    }
}
