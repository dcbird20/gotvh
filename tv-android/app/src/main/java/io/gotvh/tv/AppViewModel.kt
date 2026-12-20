package io.gotvh.tv

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil.ImageLoader
import io.gotvh.tv.data.AutorecRule
import io.gotvh.tv.data.Channel
import io.gotvh.tv.data.Program
import io.gotvh.tv.data.Recording
import io.gotvh.tv.data.Settings
import io.gotvh.tv.data.TvhClient
import io.gotvh.tv.data.TvhException
import io.gotvh.tv.player.TvPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

enum class Screen { Setup, Watch, Guide, Recordings, Rules, Playback, Search, Split }

fun nowSec(): Long = System.currentTimeMillis() / 1000

/** How many recently watched channels are kept. */
private const val RECENT_MAX = 10

class AppViewModel(app: Application) : AndroidViewModel(app) {

    val settings = Settings(app)
    val player = TvPlayer(app).also { it.showCaptions(settings.captions) }

    /** This device's away-from-home pairing (null: home network only). Declared before init: connect() reads it. */
    var away by mutableStateOf(io.gotvh.tv.data.AwayAccess.fromJson(settings.away))
        private set

    /** Phones: the TV that's playing for us (null: play here). Picking something then plays there. Declared before init. */
    var onTv by mutableStateOf<io.gotvh.tv.cast.Tv?>(null)
        private set
    private val tvSends = kotlinx.coroutines.sync.Mutex()

    /** Closed captions on/off (remembered). */
    fun toggleCaptions() {
        val on = !player.captions
        player.showCaptions(on)
        settings.captions = on
    }

    var client by mutableStateOf<TvhClient?>(null)
        private set
    /** Loads channel logos with the Tvheadend sign-in (its image cache needs it). */
    var imageLoader by mutableStateOf<ImageLoader?>(null)
        private set
    var channels by mutableStateOf<List<Channel>>(emptyList())
        private set
    var programs by mutableStateOf<Map<String, List<Program>>>(emptyMap())
        private set
    /** Guide rows with placeholders filled in, per channel; cleared when the guide or channels reload. */
    private val filled = HashMap<String, List<Program>>()
    var screen by mutableStateOf(if (settings.isConfigured) Screen.Watch else Screen.Setup)
    var currentIndex by mutableIntStateOf(0)
        private set
    /** Channel row the guide opens on (the one you were watching, or picked in the channel list). */
    var guideRow by mutableIntStateOf(0)
    /** The guide's genre filter (null = all), kept while the app runs. */
    var guideGenre by mutableStateOf<io.gotvh.tv.data.Genre?>(null)
    /** Text typed into the Recordings filter (title, channel, status words); kept while you move around the app. */
    var recordingsFilter by mutableStateOf("")
    /** Text typed into the guide's Find (programme title or description); kept while the app runs. */
    var guideFind by mutableStateOf("")
    /** Channel watched before the current one (the remote's "last channel" key). */
    private var previousIndex = -1
    /** A short message for the viewer (connection problems, "Recording scheduled"). */
    var notice by mutableStateOf<String?>(null)
    /** The Menu-key menu (Live TV, Guide, Recordings, Auto-record, Settings). */
    var menuOpen by mutableStateOf(false)

    var recorded by mutableStateOf<List<Recording>>(emptyList())
        private set
    var upcoming by mutableStateOf<List<Recording>>(emptyList())
        private set
    var rules by mutableStateOf<List<AutorecRule>>(emptyList())
        private set
    /** The recording playing on the Playback screen. */
    var playing by mutableStateOf<Recording?>(null)
        private set
    var loading by mutableStateOf(false)
        private set

    private var profiles: List<String> = listOf("pass")
    private var loadedFrom = 0L
    private var loadedTo = 0L
    /** When the channel list was last fetched (ms). */
    private var channelsCheckedAt = 0L

    val currentChannel: Channel? get() = channels.getOrNull(currentIndex)

    /** Channels watched lately, newest first (ids; kept between runs). */
    private var recentUuids by mutableStateOf(settings.recentChannels)

    /** Recently watched channels, newest first, not counting the one on now. */
    val recentChannels: List<Channel>
        get() {
            val byUuid = channels.associateBy { it.uuid }
            val current = currentChannel?.uuid
            return recentUuids.filter { it != current }.mapNotNull { byUuid[it] }
        }

    private fun rememberWatched(uuid: String) {
        if (recentUuids.firstOrNull() == uuid) return
        recentUuids = (listOf(uuid) + recentUuids.filter { it != uuid }).take(RECENT_MAX)
        settings.recentChannels = recentUuids
    }

    init {
        if (settings.isConfigured) connect()
        // Keep the guide's recording marks and "now" data fresh.
        viewModelScope.launch {
            while (true) {
                delay(5 * 60_000L)
                if (client != null) {
                    refreshChannels()
                    refreshGuide()
                }
            }
        }
    }

    private fun connect() {
        val a = away
        if (a == null) {
            start(TvhClient(settings.server, settings.username, settings.password))
            return
        }
        // Paired for away from home: at home if the home address answers, else through the front door.
        viewModelScope.launch {
            loading = true
            val home = TvhClient(settings.server, settings.username, settings.password)
            start(if (home.reachable()) home else TvhClient(settings.server, settings.username, settings.password, a))
        }
    }

    private fun start(c: TvhClient) {
        client = c
        imageLoader = ImageLoader.Builder(getApplication()).okHttpClient(c.http).build()
        viewModelScope.launch {
            loading = true
            try {
                filled.clear()
                channels = c.channels()
                channelsCheckedAt = System.currentTimeMillis()
                profiles = playbackProfiles(c)
                val last = channels.indexOfFirst { it.uuid == settings.lastChannel }
                currentIndex = if (last >= 0) last else 0
                currentChannel?.let { rememberWatched(it.uuid) }
                if (screen == Screen.Watch && onTv == null) currentChannel?.let { player.play(c, it, profiles) }
                val now = nowSec()
                loadGuide(now - 3600, now + 12 * 3600)
            } catch (e: TvhException) {
                notice = e.message
            } catch (e: IOException) {
                notice = if (c.isAway) "Can't reach your server from here (${c.base}). Check that the away-from-home setup is running."
                else "Can't reach Tvheadend at ${c.base}. Check the address under Settings (Menu in the guide)."
            } finally {
                loading = false
            }
        }
    }

    // ------------------------------------------------------------------ away from home


    /** Connected through the front door, i.e. not on the home network. */
    val isAway: Boolean get() = client?.isAway == true

    /** Back in the app (or the network changed): switch between home and away if needed. */
    fun checkRoute() {
        val c = client ?: return
        freshenGuide() // back in the app after a while: pick up server changes
        if (away == null || !settings.isConfigured) return
        viewModelScope.launch {
            val homeOk = TvhClient(settings.server, settings.username, settings.password).reachable()
            if (homeOk == c.isAway) connect()
        }
    }

    /**
     * Pair this device for away from home with a code from the admin app (Devices). Works on the
     * home network only. Returns an error message, or null when paired.
     */
    suspend fun pair(code: String): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val host = runCatching { java.net.URI(TvhClient(settings.server, "", "").base).host }.getOrNull()
            ?: return@withContext "Set the server address first."
        val name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL).distinct().joinToString(" ").trim()
        val body = org.json.JSONObject().put("code", code.filter { it.isDigit() }).put("name", name).toString()
        val req = okhttp3.Request.Builder().url("http://$host:8095/pair/api/redeem")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        try {
            okhttp3.OkHttpClient.Builder().callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext runCatching { org.json.JSONObject(text).getString("error") }.getOrDefault("Pairing failed (${r.code}).")
                }
                val a = io.gotvh.tv.data.AwayAccess.fromJson(text) ?: return@withContext "The pairing service isn't set up with its away-from-home addresses yet."
                settings.away = a.toJson()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { away = a }
                null
            }
        } catch (e: IOException) {
            "Couldn't reach the pairing service on $host. Pair at home, with the away-from-home setup running on the server."
        }
    }

    /**
     * Phones: opens the camera to read a pairing QR code and hands back its text (set by the phone
     * activity; null on TVs, which type the code instead).
     */
    var qrScanner: ((onText: (String) -> Unit) -> Unit)? = null

    /** The 8-digit code in a pairing QR code ("GOTVH-PAIR:12345678"), or null if it isn't one. */
    fun pairingCodeFromQr(text: String): String? =
        Regex("^GOTVH-PAIR:(\\d{8})$").find(text.trim())?.groupValues?.get(1)

    /** Forget the pairing (the device stays listed in the admin app until removed there). */
    fun unpair() {
        settings.away = ""
        away = null
        if (isAway) connect()
    }

    fun setAwayProfile(profile: String) {
        settings.awayProfile = profile.trim().ifEmpty { io.gotvh.tv.data.Settings.AWAY_PROFILE }
        if (isAway) connect()
    }

    /** "auto", "original" or "converted" (see [io.gotvh.tv.data.Settings.awayQuality]). */
    var awayQuality by mutableStateOf(settings.awayQuality)
        private set

    fun chooseAwayQuality(quality: String) {
        awayQuality = quality
        settings.awayQuality = quality
        if (isAway) connect()
    }

    /** On mobile data (not Wi-Fi or Ethernet) right now. */
    private fun onMobileData(): Boolean = runCatching {
        val cm = getApplication<Application>().getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    /** Away from home, convert to the smaller stream? */
    private fun convertAway(): Boolean = when (settings.awayQuality) {
        "original" -> false
        "converted" -> true
        else -> onMobileData()
    }

    /** The preferred profile first, then any H.264 profile the server has, as a fallback for codecs the TV can't play. */
    private suspend fun playbackProfiles(c: TvhClient): List<String> {
        val server = runCatching { c.streamProfiles() }.getOrDefault(emptyList())
        val preferred = settings.profile
        // GoTVH's converter is H.264 too, though its name doesn't say so.
        val converting = server.filter { it != preferred && (it == io.gotvh.tv.data.Settings.AWAY_PROFILE || Regex("h264|avc|x264", RegexOption.IGNORE_CASE).containsMatchIn(it)) }
            // GoTVH's own converter first (Android-friendly sound, and it works over HTTP), then the rest.
            .sortedBy { if (it == io.gotvh.tv.data.Settings.AWAY_PROFILE) 0 else if (it.contains("matroska", ignoreCase = true)) 1 else 2 }
        // Away from home and converting: the smaller stream first.
        val convert = c.isAway && convertAway()
        // The chosen converting profile if this server has it, else Tvheadend's own (sound may be poor).
        val awayProfile = settings.awayProfile.takeIf { server.isEmpty() || it in server }
            ?: "webtv-h264-aac-matroska".takeIf { it in server } ?: settings.awayProfile
        c.convertProfile = if (convert) awayProfile else null
        return (if (convert) listOf(awayProfile) else emptyList()) + (listOf(preferred) + converting).filter { !convert || it != awayProfile }
    }

    /** Check the address and sign-in; on success save them and start watching. Returns an error message or null. */
    suspend fun testAndSave(server: String, username: String, password: String): String? {
        val c = TvhClient(server, username, password)
        return try {
            c.serverInfo()
            if (c.channels().isEmpty()) return "Connected, but Tvheadend has no switched-on channels yet. Set them up in the admin app."
            settings.server = c.base
            settings.username = username
            settings.password = password
            screen = Screen.Watch
            connect()
            null
        } catch (e: TvhException) {
            e.message
        } catch (e: IOException) {
            "Can't reach ${c.base} (${e.message}). Check the address and port, e.g. http://192.168.1.222:9981"
        } catch (e: IllegalArgumentException) {
            "That doesn't look like an address. Try something like http://192.168.1.222:9981"
        }
    }

    // ------------------------------------------------------------------ watching

    // ------------------------------------------------------------------ play on a TV

    /** Move what's on to [tv]: the recording being watched, else the current channel. */
    fun playOnTv(tv: io.gotvh.tv.cast.Tv) {
        val r = playing?.takeIf { screen == Screen.Playback }
        val request = if (r != null) {
            saveRecordingPosition(force = true)
            io.gotvh.tv.cast.PlayRequest(io.gotvh.tv.cast.PlayRequest.Kind.Recording, r.uuid, player.exo.currentPosition.coerceAtLeast(0))
        } else {
            val ch = currentChannel ?: return
            io.gotvh.tv.cast.PlayRequest(io.gotvh.tv.cast.PlayRequest.Kind.Live, ch.uuid)
        }
        send(tv, request) {
            onTv = tv
            if (r != null) leavePlayback() else player.stop()
        }
    }

    /** Stop sending to the TV (it carries on playing) and watch on this phone again. */
    fun watchHere() {
        onTv = null
        if (screen == Screen.Watch) currentChannel?.let { ch -> client?.let { player.play(it, ch, profiles) } }
    }

    private fun send(tv: io.gotvh.tv.cast.Tv, request: io.gotvh.tv.cast.PlayRequest, done: () -> Unit = {}) {
        viewModelScope.launch {
            val error = tvSends.withLock {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { io.gotvh.tv.cast.sendToTv(tv.host, tv.port, request) }
            }
            if (error == null) done()
            notice = error ?: "Playing on ${tv.name}"
        }
    }

    /**
     * TVs: a phone asked for something. Plays it and returns null, or returns why not.
     */
    suspend fun playFromPhone(request: io.gotvh.tv.cast.PlayRequest): String? {
        val c = client
        if (c == null || screen == Screen.Setup) return "Finish setting up GoTVH on the TV first."
        when (request.kind) {
            io.gotvh.tv.cast.PlayRequest.Kind.Live -> {
                val i = channels.indexOfFirst { it.uuid == request.id }
                if (i < 0) return "The TV doesn't have that channel."
                if (splitOn) closeSplit(0) // the phone's pick gets the whole screen
                menuOpen = false
                screen = Screen.Watch
                tune(i)
            }
            io.gotvh.tv.cast.PlayRequest.Kind.Recording -> {
                val r = try {
                    (c.recordings(upcoming = false) + c.recordings(upcoming = true).filter { it.isRecordingNow })
                        .firstOrNull { it.uuid == request.id }
                } catch (e: TvhException) {
                    return "The TV couldn't load that recording: ${e.message}"
                } catch (e: IOException) {
                    return "The TV can't reach Tvheadend."
                } ?: return "The TV can't find that recording."
                if (splitOn) closeSplit(0)
                menuOpen = false
                playRecording(r, fromStart = false, startMs = request.positionMs.takeIf { it > 0 })
            }
        }
        return null
    }

    // ------------------------------------------------------------------ channels

    fun tune(index: Int) {
        val c = client ?: return
        if (channels.isEmpty()) return
        val i = Math.floorMod(index, channels.size)
        if (i != currentIndex) previousIndex = currentIndex
        currentIndex = i
        val ch = channels[i]
        settings.lastChannel = ch.uuid
        rememberWatched(ch.uuid)
        onTv?.let { send(it, io.gotvh.tv.cast.PlayRequest(io.gotvh.tv.cast.PlayRequest.Kind.Live, ch.uuid)); return }
        endRecordingPlayback()
        player.play(c, ch, profiles)
    }

    /** Leaving a recording for live TV: remember where it was, and forget it. */
    private fun endRecordingPlayback() {
        if (playing == null) return
        saveRecordingPosition(force = true)
        playing = null
    }

    /** Set by the playback bar's Channels button: Live TV opens with the channel list. */
    var requestChannelList by mutableStateOf(false)

    /** A recording is loaded in the player (playing, or paused behind another screen). */
    val recordingLoaded: Boolean get() = playing != null && player.recordingUuid != null

    /**
     * Back from a screen opened over the video (guide, recordings, search…): to whatever was
     * playing — the recording if one is loaded, else live TV. Never stops anything.
     */
    fun backToVideo() {
        menuOpen = false
        if (recordingLoaded) screen = Screen.Playback else goLive()
    }

    fun tuneUuid(uuid: String) {
        val i = channels.indexOfFirst { it.uuid == uuid }
        if (i >= 0) tune(i)
    }

    fun tunePrevious() {
        if (previousIndex >= 0) tune(previousIndex)
    }

    /** Channel for typed digits: exact number, else the first "23.x" for "23". */
    fun indexForNumber(digits: String): Int {
        val exact = channels.indexOfFirst { it.number == digits }
        if (exact >= 0) return exact
        return channels.indexOfFirst { it.number.substringBefore('.') == digits }
    }

    fun resumeIfStopped() {
        val c = client ?: return
        if (onTv != null) return
        if (splitOn) resumeSplit(c)
        if (screen == Screen.Playback || recordingLoaded) {
            val r = playing ?: return
            if (!player.exo.isPlaying && !player.tuning) player.playRecording(c, r.uuid, resumeMs(r), recordingUntil(r))
            return
        }
        val ch = currentChannel ?: return
        if (!player.exo.isPlaying && !player.tuning && !player.paused) player.play(c, ch, profiles)
    }

    // ------------------------------------------------------------------ split screen

    /** Split screen: two pictures side by side, one big with a small one in a corner, or four in a grid. */
    enum class SplitLayout { SideBySide, PictureInPicture, Grid }

    /** Players for pictures 2–4 (each made the first time it's needed). Picture 1 is [player]. */
    private val extraPlayers = List(3) { lazy { TvPlayer(getApplication()).also { it.showCaptions(settings.captions) } } }
    /** Channels in pictures 2–4 (null: not showing). Split screen is on while picture 2 has one. */
    var splitChannels by mutableStateOf<List<Channel?>>(listOf(null, null, null))
        private set
    var splitLayout by mutableStateOf(
        runCatching { SplitLayout.valueOf(settings.splitLayout) }.getOrDefault(SplitLayout.SideBySide),
    )
        private set
    /** Picture in picture: which corner the small picture sits in (0 top right, 1 bottom right, 2 bottom left, 3 top left). */
    var pipCorner by mutableIntStateOf(settings.pipCorner.coerceIn(0, 3))
        private set
    /** Which picture is highlighted (0 = the channel you were watching); its sound plays. */
    var splitActive by mutableIntStateOf(0)
        private set
    /** Two pictures: they trade places (big ↔ small, left ↔ right) without retuning anything. */
    var splitSwapped by mutableStateOf(false)
        private set

    val splitOn: Boolean get() = splitChannels[0] != null
    /** Pictures on screen in the current layout. */
    val splitCount: Int get() = if (splitLayout == SplitLayout.Grid) 4 else 2

    /** The player for picture [i] (0 = main). */
    fun splitPlayer(i: Int): TvPlayer = if (i == 0) player else extraPlayers[i - 1].value
    fun splitChannelOf(i: Int): Channel? = if (i == 0) currentChannel else splitChannels.getOrNull(i - 1)

    /** Every extra player that exists (for stopping, captions, releasing). */
    fun splitExtras(): List<TvPlayer> = extraPlayers.filter { it.isInitialized() }.map { it.value }

    /**
     * Open split screen in the last layout used: the channel you're on stays; picture 2 starts on
     * [secondUuid], or else the channel you watched before (or the next one); a grid fills the rest
     * from recent channels.
     */
    fun openSplit(secondUuid: String? = null) {
        val c = client ?: return
        if (channels.size < 2) { notice = "Split screen needs at least two channels."; return }
        menuOpen = false
        endRecordingPlayback()
        val main = currentChannel ?: return
        if (!player.isLive) player.play(c, main, profiles)
        val second = channels.firstOrNull { it.uuid == secondUuid && it.uuid != main.uuid }
            ?: splitChannels[0]?.takeIf { it.uuid != main.uuid }
            ?: recentChannels.firstOrNull()
            ?: channels[Math.floorMod(currentIndex + 1, channels.size)]
        putInPicture(1, second)
        splitSwapped = false
        if (splitLayout == SplitLayout.Grid) fillGrid()
        focusSplit(0)
        screen = Screen.Split
    }

    /** Picture [i] (1–3) shows [ch], tuning only if it isn't already. */
    private fun putInPicture(i: Int, ch: Channel) {
        val c = client ?: return
        val p = splitPlayer(i)
        if (splitChannels[i - 1]?.uuid != ch.uuid || !p.isLive) p.play(c, ch, profiles)
        splitChannels = splitChannels.toMutableList().also { it[i - 1] = ch }
        p.muted = splitActive != i
    }

    /** Grid: pictures 3 and 4 get channels not already showing — recent ones first, then the next ones. */
    private fun fillGrid() {
        for (i in 2..3) {
            if (splitChannels[i - 1] != null) continue
            val showing = (0..3).mapNotNull { splitChannelOf(it)?.uuid }.toSet()
            val pick = recentChannels.firstOrNull { it.uuid !in showing }
                ?: channels.drop(currentIndex + 1).plus(channels).firstOrNull { it.uuid !in showing }
                ?: return
            putInPicture(i, pick)
        }
    }

    /** Highlight picture [i]: its sound plays, the others are muted. */
    fun focusSplit(i: Int) {
        splitActive = i.coerceIn(0, splitCount - 1)
        player.muted = splitActive != 0
        extraPlayers.forEachIndexed { k, lp -> if (lp.isInitialized()) lp.value.muted = splitActive != k + 1 }
    }

    /** Put [ch] in picture [i]. */
    fun tuneSplit(i: Int, ch: Channel) {
        if (i == 0) {
            tuneUuid(ch.uuid)
            player.muted = splitActive != 0
        } else {
            rememberWatched(ch.uuid)
            putInPicture(i, ch)
        }
    }

    /** Next / previous channel in picture [i]. */
    fun stepSplit(i: Int, delta: Int) {
        val ch = splitChannelOf(i) ?: return
        val at = channels.indexOfFirst { it.uuid == ch.uuid }
        if (at < 0) return
        tuneSplit(i, channels[Math.floorMod(at + delta, channels.size)])
    }

    fun swapSplit() { splitSwapped = !splitSwapped }

    /** Switch layout (remembered for next time). Leaving the grid stops pictures 3 and 4. */
    fun chooseSplitLayout(layout: SplitLayout) {
        if (layout == splitLayout) return
        splitLayout = layout
        settings.splitLayout = layout.name
        if (layout == SplitLayout.Grid) {
            splitSwapped = false
            fillGrid()
        } else {
            for (i in 2..3) stopPicture(i)
            if (splitActive >= 2) focusSplit(0)
        }
    }

    /** Picture in picture: put the small picture in [corner] (0 top right, 1 bottom right, 2 bottom left, 3 top left; remembered). */
    fun placePip(corner: Int) {
        pipCorner = corner.coerceIn(0, 3)
        settings.pipCorner = pipCorner
    }

    private fun stopPicture(i: Int) {
        if (extraPlayers[i - 1].isInitialized()) extraPlayers[i - 1].value.apply { stop(); muted = false }
        splitChannels = splitChannels.toMutableList().also { it[i - 1] = null }
    }

    /** Leave split screen, keeping picture [keep] full screen (the others stop, freeing their tuners). */
    fun closeSplit(keep: Int = splitActive) {
        if (!splitOn) { if (screen == Screen.Split) screen = Screen.Watch; return }
        val kept = splitChannelOf(keep)
        for (i in 1..3) stopPicture(i)
        player.muted = false
        if (keep != 0 && kept != null) tuneUuid(kept.uuid)
        if (screen == Screen.Split) screen = Screen.Watch
    }

    /** Back in the app with split screen open: restart pictures that were stopped. */
    private fun resumeSplit(c: TvhClient) {
        for (i in 1..3) {
            val ch = splitChannels[i - 1] ?: continue
            val p = splitPlayer(i)
            if (!p.exo.isPlaying && !p.tuning && !p.paused) p.play(c, ch, profiles)
        }
    }

    /** Back to live TV from anywhere (restarts the channel if a recording was playing). */
    fun goLive() {
        if (splitOn) closeSplit(0)
        menuOpen = false
        screen = Screen.Watch
        val c = client ?: return
        val ch = currentChannel ?: return
        if (!player.isLive) {
            endRecordingPlayback()
            player.play(c, ch, profiles)
        }
    }

    fun open(target: Screen) {
        menuOpen = false
        // Somewhere else from split screen: keep the picture you were listening to.
        if (splitOn && target != Screen.Split && target != Screen.Watch) closeSplit(splitActive)
        when (target) {
            Screen.Split -> openSplit()
            Screen.Watch -> goLive()
            Screen.Guide -> {
                guideRow = currentIndex
                screen = Screen.Guide
                freshenGuide()
            }
            Screen.Recordings -> {
                screen = Screen.Recordings
                loadRecordings()
            }
            Screen.Rules -> {
                screen = Screen.Rules
                loadRules()
            }
            Screen.Search -> {
                screen = Screen.Search
                loadRecordings() // recordings are searched too
            }
            else -> screen = target
        }
    }

    // ------------------------------------------------------------------ recordings

    fun loadRecordings() {
        val c = client ?: return
        viewModelScope.launch {
            pendingPlayState?.join()
            try {
                val finished = c.recordings(upcoming = false)
                upcoming = c.recordings(upcoming = true).sortedBy { it.start }
                // Recordings still being made are watchable too (from the start, following the file as it grows).
                val inProgress = upcoming.filter { it.isRecordingNow && finished.none { f -> f.uuid == it.uuid } }
                recorded = (finished + inProgress).sortedByDescending { it.start }
            } catch (e: TvhException) {
                notice = e.message
            } catch (e: IOException) {
                notice = "Couldn't reach Tvheadend."
            }
        }
    }

    /** Where to resume: Tvheadend's saved position, or this TV's own if the server couldn't store it. */
    fun resumeMs(r: Recording): Long = when {
        r.playPositionSec > 0 -> r.playPositionSec * 1000
        r.playCount == 0 -> settings.resumePosition(r.uuid)
        else -> 0
    }

    /** Play a recording from where you left off (or from the start). */
    fun playRecording(r: Recording, fromStart: Boolean, startMs: Long? = null) {
        val c = client ?: return
        onTv?.let {
            val at = if (fromStart) 0 else resumeMs(r)
            send(it, io.gotvh.tv.cast.PlayRequest(io.gotvh.tv.cast.PlayRequest.Kind.Recording, r.uuid, at))
            return
        }
        if (playing != null && playing?.uuid != r.uuid) saveRecordingPosition(force = true)
        playing = r
        countedPlay = null
        lastPushedSec = -1
        screen = Screen.Playback
        player.playRecording(c, r.uuid, startMs ?: if (fromStart) 0 else resumeMs(r), recordingUntil(r))
    }

    /** For a recording still being made: when it's due to end (Unix seconds); else 0. */
    private fun recordingUntil(r: Recording): Long = if (r.isRecordingNow) r.stop else 0

    /** This playback has already been counted as watched (so seeking around the end doesn't count twice). */
    private var countedPlay: String? = null
    private var lastPushedSec = -1L
    private var playStateWarned = false
    /** The last watched-state save, so a reload doesn't fetch the list before it lands. */
    private var pendingPlayState: kotlinx.coroutines.Job? = null

    /**
     * Remember where playback is. The first 15 s don't count (a peek leaves it as it was); the last
     * minute or the end counts as watched. Saved in Tvheadend every 30 s of change, and always when
     * [force]d (pause, leaving).
     */
    fun saveRecordingPosition(force: Boolean = false) {
        val r = playing ?: return
        val pos = player.exo.currentPosition
        val dur = player.exo.duration
        // A recording still being made isn't "finished" at the end of what's recorded so far.
        val finished = player.ended || (!player.growing && dur > 0 && pos > dur - 60_000)
        when {
            finished -> {
                if (countedPlay == r.uuid && r.playPositionSec == 0L) return
                val count = if (countedPlay == r.uuid) r.playCount else r.playCount + 1
                countedPlay = r.uuid
                setPlayState(r, count, 0)
            }
            pos < 15_000 -> return
            else -> {
                val sec = pos / 1000
                if (!force && lastPushedSec >= 0 && kotlin.math.abs(sec - lastPushedSec) < 30) return
                setPlayState(r, r.playCount, sec)
            }
        }
    }

    fun markWatched(r: Recording, watched: Boolean) {
        setPlayState(r, if (watched) maxOf(1, r.playCount) else 0, 0)
        notice = if (watched) "Marked “${r.title}” as watched" else "Marked “${r.title}” as unwatched"
    }

    /** Update the list at once, then store it in Tvheadend (and on this TV, in case the server refuses). */
    private fun setPlayState(r: Recording, count: Int, positionSec: Long) {
        val updated = r.copy(playCount = count, playPositionSec = positionSec)
        recorded = recorded.map { if (it.uuid == r.uuid) updated else it }
        if (playing?.uuid == r.uuid) playing = updated
        settings.saveResumePosition(r.uuid, positionSec * 1000)
        lastPushedSec = positionSec
        val c = client ?: return
        pendingPlayState = viewModelScope.launch {
            try {
                c.setPlayState(r.uuid, count, positionSec)
            } catch (e: TvhException) {
                if (!playStateWarned) notice = "Tvheadend didn’t save what you’ve watched (${e.message}). This TV will remember it instead."
                playStateWarned = true
            } catch (e: IOException) {
                // Kept on this TV; the next save tries again.
            }
        }
    }

    fun leavePlayback() {
        saveRecordingPosition(force = true)
        player.stop()
        playing = null
        screen = Screen.Recordings
        loadRecordings()
    }

    fun deleteRecording(r: Recording) = dvr("Deleted “${r.title}”", reloadRecordings = true) { it.removeRecording(r.uuid) }

    fun cancelUpcoming(r: Recording) = dvr("Won’t record “${r.title}”", reloadRecordings = true) {
        if (r.isRecordingNow) it.stopRecording(r.uuid) else it.cancelRecording(r.uuid)
    }

    // ------------------------------------------------------------------ auto-record rules

    fun loadRules() {
        val c = client ?: return
        viewModelScope.launch {
            try {
                rules = c.autorecRules().sortedBy { it.label.lowercase() }
            } catch (e: TvhException) {
                notice = e.message
            } catch (e: IOException) {
                notice = "Couldn't reach Tvheadend."
            }
        }
    }

    fun setRuleEnabled(rule: AutorecRule, enabled: Boolean) =
        dvr(if (enabled) "“${rule.label}” switched on" else "“${rule.label}” switched off", reloadRules = true) { it.setEnabled(rule.uuid, enabled) }

    fun deleteRule(rule: AutorecRule) = dvr("Deleted the rule “${rule.label}”", reloadRules = true) { it.deleteNode(rule.uuid) }

    fun channelName(uuid: String): String? = channels.firstOrNull { it.uuid == uuid }?.label

    // ------------------------------------------------------------------ search

    /** What's being searched for (title, subtitle or description). */
    var searchQuery by mutableStateOf("")
        private set
    /** Programmes in the guide that match, soonest first. */
    var searchResults by mutableStateOf<List<Program>>(emptyList())
        private set
    var searching by mutableStateOf(false)
        private set
    /** Also search descriptions (remembered; on by default). Off: titles only, to narrow common words. */
    var searchDescriptions by mutableStateOf(settings.searchDescriptions)
        private set

    fun toggleSearchDescriptions() {
        val on = !searchDescriptions
        searchDescriptions = on
        settings.searchDescriptions = on
        search(searchQuery)
    }
    private var searchJob: kotlinx.coroutines.Job? = null

    /** Search the guide as you type (waits for a pause in typing). */
    fun search(query: String) {
        searchQuery = query
        searchJob?.cancel()
        val c = client ?: return
        if (query.trim().length < 2) {
            searchResults = emptyList()
            searching = false
            return
        }
        searchJob = viewModelScope.launch {
            delay(350)
            searching = true
            try {
                searchResults = c.search(query, fulltext = searchDescriptions)
            } catch (e: TvhException) {
                notice = e.message
            } catch (e: IOException) {
                notice = "Couldn't reach Tvheadend."
            } finally {
                searching = false
            }
        }
    }

    /**
     * Where the search text appears outside the title, as a short snippet ("…hosts Penn State in a
     * Big Ten…"), so a result like "College Football" shows why it matched. Null when the title matches.
     */
    fun matchSnippet(title: String, subtitle: String, description: String): String? {
        if (searchQuery.trim().length < 2) return null
        // The first word the title doesn't account for shows why this one matched.
        val word = io.gotvh.tv.data.recordingFilterTerms(searchQuery).firstOrNull { !title.contains(it, ignoreCase = true) } ?: return null
        if (subtitle.contains(word, ignoreCase = true)) return subtitle
        val i = description.indexOf(word, ignoreCase = true)
        if (i < 0) return null
        val from = (i - 40).coerceAtLeast(0)
        val to = (i + word.length + 60).coerceAtMost(description.length)
        return (if (from > 0) "…" else "") + description.substring(from, to).replace('\n', ' ').trim() + (if (to < description.length) "…" else "")
    }

    /** Recordings (finished or in progress) whose title, episode or description has every searched word. */
    fun searchRecordings(): List<Recording> {
        if (searchQuery.trim().length < 2) return emptyList()
        val terms = io.gotvh.tv.data.recordingFilterTerms(searchQuery)
        return recorded.filter {
            io.gotvh.tv.data.containsAllWords("${it.title} ${it.subtitle} ${if (searchDescriptions) it.description else ""}", terms)
        }
    }

    /** Channels the search names (by number or name). */
    fun searchChannels(): List<Channel> = io.gotvh.tv.data.matchingChannels(channels, searchQuery)

    // ------------------------------------------------------------------ guide

    /**
     * The guide row for a channel: its programmes, with every empty stretch filled by one-hour blocks
     * named after the channel (on the hour, trimmed to fit around real programmes). Placeholders are
     * only drawn here, never saved in Tvheadend, so real listings replace them as soon as they arrive.
     */
    fun programsFor(channelUuid: String): List<Program> {
        // Read both states every time so Compose redraws the row when either changes.
        val real = programs[channelUuid].orEmpty()
        val list = channels
        return filled.getOrPut(channelUuid) { withPlaceholders(channelUuid, real, list) }
    }

    /** Only what Tvheadend's guide lists (the banner and channel list use this). */
    private fun realPrograms(channelUuid: String): List<Program> = programs[channelUuid].orEmpty()

    private fun withPlaceholders(uuid: String, real: List<Program>, channels: List<Channel>): List<Program> {
        if (loadedTo <= loadedFrom) return real
        val name = channels.firstOrNull { it.uuid == uuid }?.name ?: "Channel"
        val out = ArrayList<Program>(real.size + 8)
        fun fill(from: Long, to: Long) {
            if (to - from < 120) return // a sliver between programmes isn't worth a tile
            var s = from
            while (s < to) {
                val e = minOf(s - Math.floorMod(s, 3600L) + 3600, to)
                out += Program(
                    eventId = -s, channelUuid = uuid, start = s, stop = e, title = name, subtitle = "",
                    description = "", genre = emptyList(), dvrState = "", dvrUuid = "", seriesLink = "", placeholder = true,
                )
                s = e
            }
        }
        var t = loadedFrom - Math.floorMod(loadedFrom, 3600L)
        for (p in real) {
            if (p.start > t) fill(t, p.start)
            out += p
            t = maxOf(t, p.stop)
        }
        fill(t, loadedTo)
        return out
    }

    fun nowAndNext(channelUuid: String, now: Long = nowSec()): Pair<Program?, Program?> {
        val list = realPrograms(channelUuid)
        val i = list.indexOfFirst { it.isAiring(now) }
        return if (i >= 0) list[i] to list.getOrNull(i + 1) else null to list.firstOrNull { it.start > now }
    }

    /** The next [count] programmes after the one on now. */
    fun upNext(channelUuid: String, count: Int, now: Long = nowSec()): List<Program> =
        realPrograms(channelUuid).filter { it.start > now }.take(count)

    /** Make sure the guide covers [from, to); loads more if not. */
    fun ensureGuide(from: Long, to: Long) {
        if (client == null || (from >= loadedFrom && to <= loadedTo)) return
        viewModelScope.launch { loadGuide(minOf(from, loadedFrom.takeIf { it > 0 } ?: from), maxOf(to, loadedTo)) }
    }

    private suspend fun loadGuide(from: Long, to: Long) {
        val c = client ?: return
        try {
            val fresh = c.programs(from, to)
            loadedFrom = from
            loadedTo = to
            filled.clear()
            programs = fresh
        } catch (e: TvhException) {
            notice = e.message
        } catch (e: IOException) {
            // Keep what we have; the next refresh tries again.
        }
    }

    /** Opening the guide (or back in the app): fresh channels and listings if the last check is over a minute old. */
    fun freshenGuide() {
        if (client == null || System.currentTimeMillis() - channelsCheckedAt < 60_000L) return
        channelsCheckedAt = System.currentTimeMillis()
        viewModelScope.launch {
            refreshChannels()
            refreshGuide()
        }
    }

    /**
     * Pick up channel changes made on the server (names, numbers, icons, channels added or
     * removed) without restarting, keeping the channel being watched. Doesn't retune.
     */
    private suspend fun refreshChannels() {
        val c = client ?: return
        val fresh = try { c.channels() } catch (e: TvhException) { return } catch (e: IOException) { return }
        channelsCheckedAt = System.currentTimeMillis()
        if (fresh.isEmpty() || fresh == channels) return
        val currentUuid = currentChannel?.uuid
        val previousUuid = channels.getOrNull(previousIndex)?.uuid
        filled.clear()
        channels = fresh
        currentIndex = fresh.indexOfFirst { it.uuid == currentUuid }.takeIf { it >= 0 } ?: currentIndex.coerceIn(0, fresh.size - 1)
        previousIndex = fresh.indexOfFirst { it.uuid == previousUuid }
        guideRow = guideRow.coerceIn(0, fresh.size - 1)
    }

    private suspend fun refreshGuide() {
        if (loadedTo > loadedFrom) {
            val now = nowSec()
            loadGuide(minOf(loadedFrom, now - 3600), maxOf(loadedTo, now + 12 * 3600))
        }
    }

    fun record(p: Program, series: Boolean = false) =
        dvr(if (series) "Recording every episode of “${p.title}”" else "Recording “${p.title}”", reloadRecordings = true) {
            if (series) it.recordSeries(p) else it.record(p)
        }

    /** Not recording yet: remove it. Recording now: stop and keep what's recorded so far. */
    fun cancelRecording(p: Program) =
        if (p.isRecordingNow) dvr("Stopped recording “${p.title}”") { it.stopRecording(p.dvrUuid) }
        else dvr("Won’t record “${p.title}”") { it.cancelRecording(p.dvrUuid) }

    private fun dvr(done: String, reloadRecordings: Boolean = false, reloadRules: Boolean = false, action: suspend (TvhClient) -> Unit) {
        val c = client ?: return
        viewModelScope.launch {
            try {
                action(c)
                notice = done
                if (reloadRecordings) loadRecordings()
                if (reloadRules) loadRules()
                refreshGuide()
                // Search results show what's set to record: refresh them too.
                if (searchQuery.trim().length >= 2) runCatching { searchResults = c.search(searchQuery, fulltext = searchDescriptions) }
            } catch (e: TvhException) {
                notice = e.message
            } catch (e: IOException) {
                notice = "Couldn't reach Tvheadend."
            }
        }
    }

    override fun onCleared() {
        player.release()
        splitExtras().forEach { it.release() }
    }
}
