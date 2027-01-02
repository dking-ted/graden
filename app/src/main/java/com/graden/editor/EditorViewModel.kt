package com.graden.editor

import androidx.compose.ui.graphics.asAndroidBitmap

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import com.graden.editor.cinema.FocusEdits
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Track rules, so every edit has one predictable outcome:
 *  1. Lanes form one stack, drawn as listed. V0 is the base video layer and never moves. A video layer
 *     is always above V0; among themselves the video layers can be put in any order, and the highest
 *     one with a clip under the playhead is the picture you see. Audio lanes can sit anywhere in the
 *     stack, above or below V0: their position changes nothing, every lane's sound plays.
 *     A lane keeps its name (V1, A2…) wherever it is moved; the name is not its position.
 *  2. V0 is gapless: its clips stick to each other, starting at zero. Dropping a clip on V0 inserts
 *     it at the nearest cut and the clips after it move along; removing one closes the space.
 *     To have black (or anything else) between two clips, put a picture there, e.g. the built-in Black.
 *     On every other lane a clip sits wherever it is put.
 *  3. Pictures are clips like any other and go on any video layer. Having no length of their own,
 *     they can be stretched as long as needed.
 *  4. V0 always has a lane. Every other lane exists only while it holds clips. New video layers
 *     open on top of the existing ones (so by default V0, V1, V2 run bottom to top); new audio lanes at the bottom.
 *  5. There is never a V1 without a V0: video dropped on an empty timeline lands on V0, and when
 *     V0 loses its last clip the layer above it becomes V0, keeping its clips where they are.
 *  6. Clips on one lane never overlap: a clip dropped onto another goes to the first free spot after it.
 *  7. Whatever changes V0's length at some point (insert, delete, duplicate, trim) ripples: clips on
 *     the other lanes after that point move by the same amount, so they stay in sync with V0.
 *  8. A locked track is never changed by any of the above.
 */
class EditorViewModel(app: Application) : AndroidViewModel(app) {
    companion object {
        /** How many undo steps are kept with a saved project. */
        const val HISTORY_KEPT = 60

        /** Track id of the base video layer. */
        const val V0 = 0
        /** Drop targets that create a track. */
        const val NEW_VIDEO = -1
        const val NEW_AUDIO = -2
        /** The media box's orders. */
        val MEDIA_SORTS = listOf("Newest", "Oldest", "Name A–Z", "Name Z–A", "Largest", "Longest")
    }

    data class Located(val trackId: Int, val clip: Clip, val startUs: Long)

    /**
     * Where a dragged clip would land: at [startUs] on track [trackId] (or on a new one). On V0 it is
     * an insertion: [index] is the cut it goes into (counted without the clip itself, if it is already
     * on V0) and [startUs] is where that cut is right now.
     */
    class DropTarget(
        val trackId: Int, val startUs: Long, val durationUs: Long, val index: Int = -1,
        /** On a free lane: clips starting at or after [pushFromUs] move right by [pushUs] to make room. */
        val pushFromUs: Long = 0L, val pushUs: Long = 0L,
    )

    var assets by mutableStateOf<Map<Int, MediaAsset>>(emptyMap())
        private set
    /** The lane stack from bottom to top. Order among video layers is their priority; audio can be anywhere. */
    var tracks by mutableStateOf(listOf(Track(V0, true, emptyList())))
        private set
    var playheadUs by mutableLongStateOf(0L)
        private set
    private var _pxPerSec by mutableFloatStateOf(0f)
    /** Timeline zoom. Changing it is remembered across restarts, like everything else on screen. */
    var pxPerSec: Float
        get() = _pxPerSec
        set(v) {
            _pxPerSec = v
            saveSoon()
        }
    var selectedClipId by mutableStateOf<Long?>(null)
        private set
    var movingClipId by mutableStateOf<Long?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    var mediaBoxOpen by mutableStateOf(false)
    /** The Color page's top panel shows the timeline (true) or the chosen scope. */
    var colorShowTimeline by mutableStateOf(true)
    /** The export screen is open. While it is, the editor's players hold no decoders: the export needs them all. */
    var exportOpen: Boolean
        get() = _exportOpen
        set(v) {
            _exportOpen = v
            if (v) {
                pause()
                layers.values.forEach { it.releaseAll() }
                still.stop()
                stillLoaded = null
                restExec.execute { grabbers[0].close() }
                restExec2.execute { grabbers[1].close() }
                thumbs.paused = true
                // Nothing else may hold a hardware codec while exporting: the scrub decoder, the cut page's player and
                // proxies being made all let go, and proxies carry on afterwards.
                scrub.idle()
                if (trimSession == null && trimPlayerLazy.isInitialized()) runCatching { trimPlayer.stop() }
                proxyBuilder.held = true
            } else {
                thumbs.paused = false
                proxyBuilder.held = false
                syncLayers(true)
            }
        }
    private var _exportOpen by mutableStateOf(false)

    /** A frozen copy of the project for export, read from the original files. */
    fun exportProject(output: String = meta.colorSpace): com.graden.editor.export.ExportProject {
        val norm = HashMap<Long, Float>()
        for (t in tracks) for (c in t.clips) if (c.snd.normalize) norm[c.id] = normalizeGain(c)
        val app = getApplication<Application>()
        return com.graden.editor.export.ExportBuild.build(meta, tracks, assets, assets.mapValues { originalOf(it.value) }, mutedTracks, hiddenTracks, norm, output,
            raw = { a, layer -> rawBlock(a, layer) },
            stab = { c, a, st -> stabTracks[c.id]?.takeIf { it.sig == stabSig(c) }?.track ?: Stabilizer.track(app, a, c.inUs, c.outUs, st) },
            cinemaRun = { _, a, ci -> CinemaRun.build(app, a.uri, ci) }).also { p ->
            p.duck = tracks.flatMap { it.clips }.filter { it.snd.fx.duckOn }.associate { it.id to duckCurve(it) }
            p.duckRate = duckRate
        }
    }

    /** The clip details panel, opened from the top bar. */
    var infoOpen by mutableStateOf(false)
    /** How far the lanes are scrolled up, in pixels, and how far they can go; both kept by the timeline. */
    /**
     * The timeline in its compact form: set by the editor whenever its window is wider than tall (a phone on its side,
     * a tablet or open foldable in landscape). Slimmer lanes and ruler, and no filmstrip pictures, so more lanes fit.
     */
    var timelineCompact by mutableStateOf(false)

    /** Lane height multiplier, changed by pinching up and down on the timeline. */
    private var _laneScale by mutableFloatStateOf(1f)
    var laneScale: Float
        get() = _laneScale
        set(v) {
            _laneScale = v
            saveSoon()
        }
    var laneScroll by mutableFloatStateOf(0f)
    var laneScrollMax = 0f

    fun scrollLanesBy(px: Float) {
        laneScroll = (laneScroll + px).coerceIn(0f, laneScrollMax)
    }
    private var _snap by mutableStateOf(true)
    var snapEnabled: Boolean
        get() = _snap
        set(v) {
            _snap = v
            saveSoon()
        }
    /** Snap distance in pixels, set by the timeline from the screen density. */
    var snapPx = 24f
    /** Where the magnet has just pulled something (a clip edge being moved or trimmed, or the playhead): the timeline
     *  draws a guide line there, as other editors do, so it is clear what lined up with what. Null when nothing is held. */
    var snapGuideUs by mutableStateOf<Long?>(null)
        private set
    private var lastGuide = -1L

    /** Shows the guide at [edge] (null hides it), with a tick each time it lands on a new edge. */
    private fun guide(edge: Long?) {
        if (edge != null && edge != lastGuide) hapticTick++
        lastGuide = edge ?: -1L
        snapGuideUs = edge
    }

    /**
     * The nearest edge to [us] within the snap distance: the timeline's start and end, the playhead (unless
     * [withPlayhead] is false) and both ends of every clip, except clip [exceptId] and, if given, the clips of lane
     * [exceptLane] (they are moving with the edit). Null if none is near, or the magnet is off.
     */
    private fun nearEdge(us: Long, exceptId: Long?, exceptLane: Int? = null, withPlayhead: Boolean = true, playhead: Long = playheadUs): Long? {
        if (!snapEnabled || pxPerSec <= 0f) return null
        var best: Long? = null
        var bestD = (snapPx / pxPerSec * 1e6f).toLong()
        fun consider(e: Long) { val d = abs(e - us); if (e >= 0 && d < bestD) { bestD = d; best = e } }
        consider(0L)
        if (withPlayhead) consider(playhead)
        for (t in tracks) if (t.id != exceptLane) for (c in t.clips) {
            if (c.id != exceptId) { consider(c.startUs); consider(c.endUs) }
            // Beats and flags catch too; a clip's own stay where they are while its edges are pulled, so they count as well.
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        return best
    }
    var drop by mutableStateOf<DropTarget?>(null)
        private set

    /** Bumped when a dragged clip clicks into a slot (snap, new lane): the UI answers with a light tick. */
    var hapticTick by mutableIntStateOf(0)
        private set
    /** Bumped when a drag is completed: the UI answers with a firmer confirmation. */
    var confirmTick by mutableIntStateOf(0)
        private set
    /** -1 or 1 while the left or right edge of the selected clip is being trimmed, else 0. */
    var trimSide by mutableIntStateOf(0)
        private set
    /** The clip whose beats are being marked; null when the panel is shut. */
    var beatsClipId by mutableStateOf<Long?>(null)
        private set
    /** How fast the timeline plays: 1, or half while marking beats by ear. */
    var playRate by mutableFloatStateOf(1f)
        private set
    private var lastDropLane = Int.MIN_VALUE
    private var lastDropSlot = -1L

    var mutedTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    var hiddenTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    var lockedTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** Video layers that currently have a clip under the playhead. */
    val trackVisible = mutableStateMapOf<Int, Boolean>()
    /** Which of a lane's two players is the one on screen. */
    val layerActive = mutableStateMapOf<Int, Int>()

    /** Scrub proxy file per asset id, once built. */
    var proxies by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    /** Playback proxy per asset id. Playback uses these; the original shows only while paused. */
    var playProxies by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    /** The proxy job running right now: asset id (-1 when idle), kind and percent. */
    var jobAssetId by mutableIntStateOf(-1)
        private set
    var jobKind by mutableStateOf<ProxyBuilder.Kind?>(null)
        private set
    var jobPercent by mutableIntStateOf(0)
        private set
    /** Proxy jobs being tried again, with the attempt number; they always finish in the end, nothing is given up. */
    private var retrying by mutableStateOf<Map<Pair<Int, ProxyBuilder.Kind>, Int>>(emptyMap())
    /** Why a file's proxy job last failed (shown in the import window, so a stuck import says what is wrong). */
    var proxyFailures by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    /** Files the person chose to use as they are, without proxies, after proxies kept failing. */
    var proxySkipped by mutableStateOf<Set<Int>>(emptySet())
        private set

    /** Files still being analysed, or that could not be read. */
    class ImportItem(val key: String, val name: String, val failed: Boolean)
    var importQueue by mutableStateOf<List<ImportItem>>(emptyList())
        private set

    /** True while the preview shows the proxy scrub frame instead of the full-quality players. */
    var showProxy by mutableStateOf(false)
        private set
    var overlayAspect by mutableFloatStateOf(16f / 9f)
        private set

    private val main = Handler(Looper.getMainLooper())
    val thumbs = ThumbnailCache(app)
    val waves = WaveformCache(app)
    val scrub = ScrubDecoder { path ->
        main.post {
            if (proxyActive) showProxy = true
        }
    }

    /** The clip whose frame the scrub picture is showing now (for its grade), set with its shape. */
    var scrubClip by mutableStateOf<Clip?>(null)
        private set

    /** Asks the scrub decoder for [path] at [sourceUs]; its shape and look follow once its frame is on screen. */
    /**
     * Asks the scrub decoder for [path] at [sourceUs], and gives the scrub picture that clip's shape, place and look. The
     * picture view itself holds a new shape back until that clip's first frame is on it (see GradedVideoView).
     */
    private fun scrubShow(path: String, sourceUs: Long, aspect: Float, tf: Tf, clip: Clip?) {
        overlayAspect = aspect
        scrubTf = tf
        scrubClip = clip
        scrub.show(path, sourceUs, aspect)
    }
    private val layers = HashMap<Int, LayerPlayer>()

    /**
     * Shows the original file's frame while paused. Playback runs from proxies, so when the playhead
     * comes to rest this player loads the full-resolution frame of the picture on top and covers them.
     */
    val still: ExoPlayer = ExoPlayer.Builder(app)
        // It only ever shows one frame of an original, which can run at hundreds of megabits a second: a short,
        // small read-ahead is all it needs, and the default (sized for streaming) would hold a huge amount of it.
        .setLoadControl(
            androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(500, 1_000, 100, 100)
                .setTargetBufferBytes(24 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        )
        .build().apply {
        volume = 0f
        setSeekParameters(SeekParameters.EXACT)
        addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                // A file that cannot be seeked (some fragmented MP4s) would only ever show its first frame
                // here, so for those the proxy frame is left in place.
                if (stillWanted && isCurrentMediaItemSeekable) {
                    if (!stillVisible) android.util.Log.d("PlayProbe", "STILL shown after ${(System.nanoTime() - stillAskedAt) / 1_000_000}ms ${stillSource?.substringAfterLast('/')}")
                    stillVisible = true
                }
                // Found one: make it a seekable copy, so from now on the original can be shown here.
                if (!isCurrentMediaItemSeekable) assets.values.firstOrNull { it.uri == stillSource }?.let { proxyBuilder.makeSeekable(it) }
            }
        })
    }
    var stillVisible by mutableStateOf(false)
        private set

    /**
     * Lanes whose picture at rest is the original's frame instead of the proxy's: trackId to the frame it shows. Set
     * one lane at a time as the frames arrive; cleared the moment anything moves.
     */
    var restReady by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    private val restExec = Executors.newSingleThreadExecutor { r -> Thread(r, "rest-frames").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var restGen = 0
    private var restKey: String? = null
    private val restLater = Runnable { refineRest() }
    private var restTries = 0
    /** Lanes whose native frame is already being fetched in this pause. */
    private val restQueued = HashSet<Int>()
    /** Decode the exact frames for [refineRest]: two at a time, each worker with its own decoder. */
    private val restExec2 = Executors.newSingleThreadExecutor { r -> Thread(r, "rest-frames-2").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val grabbers = listOf(ExactFrameGrabber(app), ExactFrameGrabber(app))
    private val REST_WORKERS = 1
    private var stillWanted = false
    private var stillSource: String? = null
    private var stillLoaded: String? = null
    private var stillAskedAt = 0L
    // A plain split leaves two clips that continue straight on in the same file. For playback they are
    // one piece, so there is nothing to hand over at the split. Cached per clip list.
    private val joined = HashMap<Int, Pair<List<Clip>, List<Clip>>>()
    private val proxyBuilder = ProxyBuilder(app, { id, kind, path ->
        // A job queued for another project can finish after switching; its file must belong to this asset.
        val mine = assets[id]?.let { path.contains("${it.uri.hashCode().toUInt()}_${it.durationUs}") } == true
        if (mine && kind != ProxyBuilder.Kind.SEEKABLE) proxyFailures = proxyFailures - id
        if (!mine) Unit
        else if (kind == ProxyBuilder.Kind.SEEKABLE) {
            seekables = seekables + (id to path)
            stillLoaded = null
            updateStill()
        } else if (kind == ProxyBuilder.Kind.SCRUB) {
            retrying = retrying - (id to kind)
            proxies = proxies + (id to path)
            // A clip that was waiting for any proxy at all can play now.
            if (id !in playProxies) syncLayers(true)
        }
        else {
            retrying = retrying - (id to kind)
            playProxies = playProxies + (id to path)
            syncLayers(true)
        }
    }, { id, kind, percent ->
        val wasBusy = jobAssetId != -1
        jobAssetId = id
        jobKind = kind
        jobPercent = percent
        // While clips are being prepared the app keeps running in the background, with a notification; when the
        // last one is done (or the work is cancelled) that stops.
        if (id != -1) {
            ProxyJob.title = if (cinemaServiceOn) "Cinema analysis" else "Getting your clips ready"
            ProxyJob.name = assets[id]?.name ?: ""
            ProxyJob.percent = percent
            ProxyJob.beat = android.os.SystemClock.elapsedRealtime()
            ProxyService.start(app)
        } else if (!cinemaServiceOn) ProxyService.stop(app)
        // When the last proxy is done, the parked players and the full-quality still come back.
        if (wasBusy && id == -1) syncLayers(true)
    }, { id, kind, attempt, why ->
        retrying = retrying + ((id to kind) to attempt)
        proxyFailures = proxyFailures + (id to "${if (kind == ProxyBuilder.Kind.SCRUB) "Scrub" else "Edit"} proxy failed: $why (try $attempt)")
    }, { releaseIdleCodecs() })

    /**
     * The proxy builder could not get a hardware codec: the editor lets go of the ones it is not using at this moment
     * (players parked on clips that are not on screen, and the still of the original while it is hidden). They are
     * opened again when needed.
     */
    private fun releaseIdleCodecs() {
        layers.values.forEach { it.releaseIdle() }
        restExec.execute { grabbers[0].close() }
        restExec2.execute { grabbers[1].close() }
        if (!stillVisible) {
            still.stop()
            stillLoaded = null
        }
    }

    private val projects = Projects(app)
    private var store: ProjectStore? = null

    /** The open project, or null on the dashboard. */
    var projectId by mutableStateOf<String?>(null)
        private set
    var meta by mutableStateOf(ProjectMeta(ProjectMeta.defaultName(), System.currentTimeMillis()))
        private set
    var projectList by mutableStateOf<List<ProjectSummary>>(emptyList())
        private set
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val undo = ArrayDeque<List<Track>>()
    private val redo = ArrayDeque<List<Track>>()
    private var nextClipId = 1L
    private var nextTrackId = 1
    private var scrubbing = false
    private var proxyActive = false
    private var lastFrameNanos = 0L
    private var startHoldUntil = 0L

    private var trimOrig: Located? = null
    private var trimLeft = false
    private var trimOrigPlayhead = 0L
    private var trimBefore: List<Track>? = null
    private var trimProxy: String? = null
    private var moveOrig: Located? = null
    /** When the picked-up clip belongs to a group that goes with it: every clip of the group; else null. */
    private var moveGroup: List<Located>? = null

    val totalUs: Long get() = tracks.maxOfOrNull { it.endUs } ?: 0L
    /** The project's frame rate, chosen when it was created: timecodes and frame steps follow it. */
    val fps: Float get() = meta.fps
    /** The asset whose picture is on top at the playhead. */
    val currentAsset: MediaAsset? get() = topVideoAt(playheadUs)?.let { assets[it.clip.assetId] }

    fun layer(id: Int): LayerPlayer? = layers[id]

    /** The player showing the picture on top right now, for the frame-rate meter. */
    fun topPlayer(): ExoPlayer? = topVideoAt(playheadUs)?.let { layers[it.trackId]?.shownPlayer }

    fun labelOf(trackId: Int): String = tracks.firstOrNull { it.id == trackId }?.name ?: ""

    /** The name a newly created lane of this kind would get: one past the highest in use. */
    fun nextName(video: Boolean, among: List<Track> = tracks): String {
        val n = (among.filter { it.video == video }.mapNotNull { it.name.drop(1).toIntOrNull() }.maxOrNull() ?: 0) + 1
        return (if (video) "V" else "A") + n
    }

    fun locate(clipId: Long): Located? {
        for (t in tracks) t.clips.firstOrNull { it.id == clipId }?.let { return Located(t.id, it, it.startUs) }
        return null
    }

    /** Rule 1: the highest video layer that is not hidden and has a clip at [us]. */
    private fun topVideoAt(us: Long): Located? {
        for (t in tracks.asReversed()) {
            if (!t.pictures || t.id in hiddenTracks) continue
            t.clipAt(us)?.let { return Located(t.id, it, it.startUs) }
        }
        return null
    }

    /** The built-in Black picture, for filling a stretch of the frame with nothing. Created once on disk. */
    private fun blackUri(): String {
        val f = File(getApplication<Application>().filesDir, "black.png")
        if (!f.exists()) {
            val b = android.graphics.Bitmap.createBitmap(320, 180, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.BLACK)
            f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        return Uri.fromFile(f).toString()
    }

    private fun withBlack(pool: Map<Int, MediaAsset>, uri: String): Map<Int, MediaAsset> {
        if (pool.values.any { it.uri == uri }) return pool
        val id = (pool.keys.maxOrNull() ?: 0) + 1
        return pool + (id to MediaAsset(id, uri, "Black", MediaProbe.PICTURE_US, 320, 180, 30f, false, false, "image/png"))
    }

    init {
        MatteStore.init(getApplication<Application>().filesDir)
        apply(tracks, save = false)
        refreshProjects()
    }

    // ---- projects ------------------------------------------------------------------

    init {
        // Once at start: reclaim proxies and waveforms of media no project uses any more.
        viewModelScope.launch(Dispatchers.IO) { runCatching { projects.cleanCaches() } }
    }

    fun refreshProjects() {
        viewModelScope.launch {
            projectList = withContext(Dispatchers.IO) { runCatching { projects.list() }.getOrDefault(emptyList()) }
            projectsLoaded = true
        }
    }

    private var projectsLoaded = false

    /**
     * False while the app gets ready at launch: the preview's shaders, the project list and the first covers. The
     * start-up screen shows meanwhile, so everything after it is smooth.
     */
    var startupReady by mutableStateOf(false)
        private set
    /** How far getting ready is, 0..1, for the start-up screen. */
    var startupProgress by mutableFloatStateOf(0f)
        private set

    init {
        viewModelScope.launch {
            val t0 = android.os.SystemClock.uptimeMillis()
            fun elapsed() = android.os.SystemClock.uptimeMillis() - t0
            while (!projectsLoaded && elapsed() < 6000) { startupProgress = 0.15f; kotlinx.coroutines.delay(16) }
            startupProgress = 0.35f
            // The covers the screen will show first.
            val covers = projectList.take(8).mapNotNull { it.cover }
            covers.forEach { thumbs.get(it, 0L) }
            while (elapsed() < 8000) {
                val got = covers.count { thumbs.has(it, 0L) }
                // The start never waits for the grade shaders: they are made in the background, and the preview shows
                // the plain picture until they are ready.
                startupProgress = 0.35f + 0.65f * (if (covers.isEmpty()) 1f else got / covers.size.toFloat())
                if (got == covers.size) break
                // Covers that cannot be read do not hold up the start for long.
                if (elapsed() > 1500) break
                kotlinx.coroutines.delay(30)
            }
            startupProgress = 1f
            kotlinx.coroutines.delay(120)
            startupReady = true
        }
    }

    /** Starts a project with the settings from the new-project sheet, and opens it. */
    fun createProject(settings: ProjectMeta) {
        viewModelScope.launch {
            val name = settings.name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { ProjectMeta.defaultName() }
            val id = withContext(Dispatchers.IO) { projects.create(settings.copy(name = name, created = System.currentTimeMillis())) }
            openProject(id)
        }
    }

    /**
     * Media shared to Graden from a gallery or file manager: kept in the app's own storage (a share's permission ends
     * with it), then a new project in the shape of the first picture, with everything shared laid on the timeline.
     */
    fun openShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            while (!startupReady) kotlinx.coroutines.delay(50)
            tell(if (uris.size == 1) "Opening shared media…" else "Opening ${uris.size} shared files…")
            val files = withContext(Dispatchers.IO) {
                val dir = File(app.filesDir, "shared").apply { mkdirs() }
                uris.mapNotNull { u ->
                    runCatching {
                        val name = MediaProbe.displayName(app, u).replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "media" }
                        val f = File(dir, "${System.currentTimeMillis()}_$name")
                        app.contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 20) } }
                        Uri.fromFile(f)
                    }.onFailure { android.util.Log.w("Graden", "shared file not read", it) }.getOrNull()
                }
            }
            if (files.isEmpty()) { tell("Couldn't read the shared media"); return@launch }
            val first = withContext(Dispatchers.IO) { files.firstNotNullOfOrNull { u -> MediaProbe.probe(app, u)?.takeIf { !it.isAudio && it.width > 0 } } }
            var meta = ProjectMeta(ProjectMeta.defaultName(), System.currentTimeMillis())
            if (first != null) {
                // The project takes the media's own shape and size (short side up to 4K's), and a video's frame rate.
                val w = first.width; val h = first.height
                val short = minOf(w, h).coerceAtMost(2160)
                val scale = short.toFloat() / minOf(w, h)
                meta = ProjectMeta.custom(meta.copy(shortSide = short), (w * scale).toInt() / 2 * 2, (h * scale).toInt() / 2 * 2)
                if (!first.isImage && first.fps in 1f..240f) meta = meta.copy(fps = first.fps)
            }
            val id = withContext(Dispatchers.IO) { projects.create(meta) }
            openProject(id)
            while (projectId != id) kotlinx.coroutines.delay(30)
            val before = assets.keys
            import(files)
            importJobs.lastOrNull()?.join()
            importOpen = false
            files.forEach { u -> assets.values.firstOrNull { it.uri == u.toString() && it.id !in before }?.let(::addAsset) }
            selectedClipId = null
        }
    }

    /** Opens a project: everything comes back as it was left, including zoom, lanes and playhead. */
    fun openProject(id: String) {
        if (projectId != null) closeProject()
        viewModelScope.launch {
            val st = projects.store(id)
            val black = withContext(Dispatchers.IO) { runCatching { blackUri() }.getOrNull() }
            val loaded = withContext(Dispatchers.IO) { st.load() } ?: return@launch
            store = st
            meta = loaded.meta
            // Nothing carries over from the previous project.
            undo.clear()
            redo.clear()
            withContext(Dispatchers.IO) { runCatching { st.loadHistory() }.getOrNull() }?.let { (u, r) ->
                undo.addAll(u)
                redo.addAll(r)
            }
            selectedClipId = null
            importQueue = emptyList()
            importOpen = false
            importSession = emptyList()
            proxies = emptyMap()
            playProxies = emptyMap()
            seekables = emptyMap()
            retrying = emptyMap()
            proxyFailures = emptyMap()
            proxySkipped = emptySet()
            clearDrop()
            fxTarget = null
            assets = if (black != null) withBlack(loaded.assets, black) else loaded.assets
            probeColours()
            assets.values.forEach {
                proxyBuilder.enqueue(it)
                waves.request(it)
            }
            fillFileInfo()
            nextClipId = (loaded.tracks.flatMap { it.clips }.maxOfOrNull { it.id } ?: 0L) + 1
            nextTrackId = (loaded.tracks.maxOfOrNull { it.id } ?: 0) + 1
            val ui = loaded.ui
            _pxPerSec = if (ui.pxPerSec > 0f) ui.pxPerSec else _pxPerSec
            _laneScale = ui.laneScale.coerceIn(0.5f, 2.2f)
            _snap = ui.snap
            mutedTracks = ui.muted
            hiddenTracks = ui.hidden
            lockedTracks = ui.locked
            laneScroll = 0f
            playheadUs = ui.playheadUs
            markers = ui.markers
            apply(loaded.tracks, save = false)
            projectId = id
        }
    }

    /** Back to the dashboard. The project is written first. */
    fun closeProject() {
        pause()
        flush()
        main.removeCallbacks(saveHistoryLater)
        saveHistoryLater.run()
        store = null
        projectId = null
        mediaBoxOpen = false
        importJobs.forEach { it.cancel() }
        importJobs.clear()
        importOpen = false
        importSession = emptyList()
        notice = null
        groupPick = null
        closeColor()
        reverseJobs.values.forEach { it.cancel() }
        reverseJobs.clear()
        reversing = emptyMap()
        apply(listOf(Track(V0, true, emptyList())), save = false)
        refreshProjects()
    }

    /** Applies settings changed from the editor's project settings sheet. */
    fun updateMeta(m: ProjectMeta) {
        meta = m.copy(name = m.name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { meta.name }, created = meta.created)
        save()
    }

    /**
     * For the "Centre" setting: how much to enlarge lane [t]'s picture beyond "fit" so the clip under the
     * playhead shows at its own pixel size against the timeline resolution. 1 for every other setting.
     */
    fun centreScale(t: Track): Float = t.clipAt(playheadUs)?.let(::centreScaleOf) ?: 1f

    fun centreScaleOf(c: Clip): Float {
        if (meta.scaling != "Centre") return 1f
        val a = assets[c.assetId] ?: return 1f
        if (a.width <= 0 || a.height <= 0) return 1f
        return maxOf(a.width.toFloat() / meta.width, a.height.toFloat() / meta.height)
    }

    /** A timeline time as timecode at the project's frame rate. */
    fun tc(us: Long): String = timecode(us, fps)

    fun renameProject(name: String) {
        val n = name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { ProjectMeta.defaultName() }
        meta = meta.copy(name = n)
        save()
    }

    /** Set to open the new-project sheet once the projects screen shows (e.g. from the end of an export). */
    var askNewProject by mutableStateOf(false)

    /** Renames a project from the projects screen. */
    fun renameProjectById(id: String, name: String) {
        val n = name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { return }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { projects.rename(id, n) } }
            refreshProjects()
        }
    }

    /** 0..1 while a project is being exported or imported as a .graden file; null otherwise. */
    var bundleProgress by mutableStateOf<Float?>(null)
    var bundleMessage by mutableStateOf<String?>(null)

    /** Writes project [id] (the open one when null) to [uri] as a .graden file. */
    fun exportProjectBundle(id: String?, uri: android.net.Uri) {
        val pid = id ?: projectId ?: return
        if (id == null) flush()
        viewModelScope.launch {
            bundleProgress = 0f
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "w")!!.use { o -> projects.exportBundle(pid, o) { p -> bundleProgress = p } }
                }.isSuccess
            }
            bundleProgress = null
            bundleMessage = if (ok) "Project exported" else "Couldn't export the project"
        }
    }

    /** Opens a .graden file as a new project. */
    fun importProjectBundle(uri: android.net.Uri) {
        viewModelScope.launch {
            bundleProgress = 0f
            val r = withContext(Dispatchers.IO) { runCatching { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { projects.importBundle(it) } } }
            bundleProgress = null
            // Say what actually went wrong (no space left, a damaged file, a project from an unknown version...).
            bundleMessage = r.fold({ "Project imported" }, { e -> "Couldn't import: ${e.message ?: e.javaClass.simpleName}" })
            refreshProjects()
        }
    }

    /** Copies a project, as "<name> copy", next to it. */
    fun duplicateProject(id: String) {
        val src = projectList.firstOrNull { it.id == id } ?: return
        val n = (src.meta.name.take(ProjectMeta.MAX_NAME - 5) + " copy").take(ProjectMeta.MAX_NAME)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { projects.duplicate(id, n) } }
            refreshProjects()
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                projects.delete(id)
                runCatching { projects.cleanCaches() }
            }
            refreshProjects()
        }
    }

    // ---- media pool ----------------------------------------------------------------

    class Status(val text: String, val percent: Int?, val ready: Boolean)

    /** Where [a] is in the import pipeline, for the media window. */
    fun statusOf(a: MediaAsset): Status {
        if (a.isAudio) return Status("Ready · audio", null, true)
        if (a.isImage) return Status("Ready · picture", null, true)
        if (a.id in proxySkipped) return Status("Ready · original file", null, true)
        val side = DeviceProfiler.proxyShortSide(a.tier)
        if (jobAssetId == a.id) {
            val what = if (jobKind == ProxyBuilder.Kind.SCRUB) "Scrub proxy" else "Edit proxy ${side}p"
            return Status("$what $jobPercent%", jobPercent, false)
        }
        retrying[a.id to ProxyBuilder.Kind.PLAY]?.let { return Status("Edit proxy · retrying (try ${it + 1})", null, false) }
        retrying[a.id to ProxyBuilder.Kind.SCRUB]?.let { return Status("Scrub proxy · retrying (try ${it + 1})", null, false) }
        val scrubDone = a.id in proxies
        val playDone = !DeviceProfiler.needsPlayProxy(a) || a.id in playProxies
        return when {
            !scrubDone || !playDone -> Status("Queued", null, false)
            else -> Status("Ready · edit proxy ${side}p", null, true)
        }
    }

    /**
     * The import window: the files picked together, shown with their proxies being made until every one is ready to
     * edit. Closing it early cancels the files that are not finished.
     */
    var importOpen by mutableStateOf(false)
    var importSession by mutableStateOf<List<Int>>(emptyList())
    private val importJobs = mutableListOf<kotlinx.coroutines.Job>()

    /** Every file in the import window is read and has its proxies. */
    val importFinished: Boolean
        get() = importQueue.none { !it.failed } && importSession.all { id -> assets[id]?.let { statusOf(it).ready } ?: true }

    /** All done: the window closes and the media box opens, ready to drag the new files onto the timeline. */
    fun finishImport() {
        // The list stays while the window fades out; the next import starts a new one.
        importOpen = false
        importJobs.clear()
        if (importToTimeline && importSession.isNotEmpty()) {
            addAssets(importSession.mapNotNull { assets[it] })
            mediaBoxOpen = false
        } else mediaBoxOpen = true
    }

    /** Imported files go straight onto the timeline, in the order they were picked (remembered on this phone). */
    var importToTimeline by mutableStateOf(getApplication<Application>().getSharedPreferences("media", 0).getBoolean("toTimeline", false))
        private set
    fun chooseImportToTimeline(v: Boolean) { importToTimeline = v; getApplication<Application>().getSharedPreferences("media", 0).edit().putBoolean("toTimeline", v).apply() }

    /** How long a photo lasts when added (µs); its edges are dragged on the timeline to change that. */
    val photoUs = 3_000_000L

    /** Puts [list] one after another at the end of V0 (sounds on the first audio lane), as one undo step. */
    fun addAssets(list: List<MediaAsset>) {
        if (list.isEmpty() || V0 in lockedTracks) return
        var ts = tracks
        var last: Long? = null
        for (a in list) {
            val clip = Clip(nextClipId++, a.id, 0L, if (a.isImage) photoUs else a.durationUs)
            ts = if (a.isAudio) {
                val t = ts.filter { !it.video && it.id !in lockedTracks }.minByOrNull { it.id }
                val at = t?.endUs ?: 0L
                insert(ts, clip, t?.id ?: NEW_AUDIO, false, at)
            } else insert(ts, clip, V0, true, ts.first { it.id == V0 }.endUs)
            last = clip.id
        }
        commit(ts)
        selectedClipId = last
        tell("${list.size} added to the timeline")
    }

    /**
     * Proxies keep failing on this phone: stop making them for the files of this import that are not ready, and use the
     * original files as they are. Editing works; playback is just heavier than with proxies.
     */
    fun useOriginalsForImport() {
        val stuck = importSession.filter { id -> assets[id]?.let { !statusOf(it).ready } ?: false }.toSet()
        if (stuck.isEmpty()) return
        proxySkipped = proxySkipped + stuck
        proxyBuilder.cancel(stuck)
        retrying = retrying.filterKeys { it.first !in stuck }
        proxyFailures = proxyFailures - stuck
        save()
    }

    /** Closing the import window early: files still being read or made into proxies are not imported. */
    fun cancelImport() {
        importJobs.forEach { it.cancel() }
        importJobs.clear()
        importQueue = importQueue.filter { it.failed }
        val unfinished = importSession.filter { id -> assets[id]?.let { !statusOf(it).ready } ?: false }.toSet()
        dropAssets(unfinished)
        importOpen = false
        importSession = emptyList()
        mediaBoxOpen = true
    }

    /** The built-in Black picture: part of every project, so it cannot be deleted. */
    // Asked for every tile on every frame: compare against the path, never touch the disk here.
    private val blackPath by lazy { Uri.fromFile(File(getApplication<Application>().filesDir, "black.png")).toString() }
    fun isBuiltIn(a: MediaAsset) = a.uri == blackPath

    // ---- the media box: sections, order, and the media of other projects -----------------------------------

    /** The media box section shown: "All", "Video", "Text", "Images", "GIFs", "Audio" or "MCRAW". */
    var mediaTab by mutableStateOf("All")
    /** How the media box is ordered ([MEDIA_SORTS]); newest first unless changed (kept for next time). */
    var mediaSort by mutableIntStateOf(app.getSharedPreferences("media", 0).getInt("sort", 0))
        private set
    fun chooseMediaSort(i: Int) { mediaSort = i; getApplication<Application>().getSharedPreferences("media", 0).edit().putInt("sort", i).apply() }

    /** [items] in the media box's order. */
    fun <T> sortMedia(items: List<T>, asset: (T) -> MediaAsset): List<T> = when (mediaSort) {
        1 -> items.sortedWith(compareBy({ asset(it).dateMs }, { asset(it).id }))
        2 -> items.sortedBy { asset(it).name.lowercase() }
        3 -> items.sortedByDescending { asset(it).name.lowercase() }
        4 -> items.sortedByDescending { asset(it).bytes }
        5 -> items.sortedByDescending { asset(it).durationUs }
        else -> items.sortedWith(compareByDescending<T> { asset(it).dateMs }.thenByDescending { asset(it).id })
    }

    /** Whether [a] belongs in media box section [tab]. */
    fun inMediaTab(a: MediaAsset, tab: String) = when (tab) {
        "Video" -> !a.isAudio && !a.isImage && !a.isRaw
        "Images" -> a.isImage && !a.isGif
        "GIFs" -> a.isGif
        "Audio" -> a.isAudio
        "MCRAW" -> a.isRaw
        else -> true
    }

    /** Media of the other projects (their project's name, the file), for using here too; newest projects first. */
    var otherMedia by mutableStateOf<List<Pair<String, MediaAsset>>>(emptyList())
        private set

    /** Looks through the other projects for media this one hasn't got (each file once). */
    fun loadOtherMedia() {
        val here = projectId
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                val black = runCatching { blackUri() }.getOrNull()
                val seen = HashSet<String>()
                projects.list().filter { it.id != here }.flatMap { p ->
                    val loaded = runCatching { projects.store(p.id).load() }.getOrNull() ?: return@flatMap emptyList()
                    loaded.assets.values.filter { !it.isReversed && it.uri != black && seen.add(it.raw ?: it.uri) }.map { p.meta.name to it }
                }
            }
            val mine = assets.values.map { it.raw ?: it.uri }.toSet()
            otherMedia = found.filter { (_, a) -> (a.raw ?: a.uri) !in mine }
        }
    }

    /** Brings [a] from another project into this one (its proxies are shared, so it is ready at once); this one's copy. */
    fun adopt(a: MediaAsset): MediaAsset {
        assets.values.firstOrNull { (it.raw ?: it.uri) == (a.raw ?: a.uri) }?.let { return it }
        val b = a.copy(id = (assets.keys.maxOrNull() ?: 0) + 1)
        assets = assets + (b.id to b)
        otherMedia = otherMedia.filter { it.second.uri != a.uri }
        proxyBuilder.enqueue(b)
        if (b.hdr) probeColours()
        waves.request(b)
        save()
        return b
    }

    /** Sizes and dates of media imported before they were kept, read now for sorting. */
    private fun fillFileInfo() {
        val app = getApplication<Application>()
        val missing = assets.values.filter { it.dateMs == 0L && !isBuiltIn(it) && !it.isReversed }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) { missing.associate { a -> a.id to MediaProbe.fileInfo(app, Uri.parse(a.raw ?: a.uri)) } }
            assets = assets.mapValues { (id, a) -> info[id]?.let { (b, d) -> a.copy(bytes = b, dateMs = d.takeIf { it > 0 } ?: 1L) } ?: a }
            save()
        }
    }

    /** How far [a] is through its import, 0 to 1: both proxies counted as one step. */
    fun importProgress(a: MediaAsset): Float {
        if (statusOf(a).ready) return 1f
        val needPlay = DeviceProfiler.needsPlayProxy(a)
        val running = if (jobAssetId == a.id) jobPercent / 100f else 0f
        return when {
            a.id !in proxies -> (if (jobKind == ProxyBuilder.Kind.SCRUB) running else 0f) * (if (needPlay) 0.2f else 1f)
            needPlay && a.id !in playProxies -> 0.2f + 0.8f * (if (jobKind == ProxyBuilder.Kind.PLAY) running else 0f)
            else -> 1f
        }.coerceIn(0f, 0.99f)
    }

    // ---- colour management --------------------------------------------------------------

    /** Bumped when HDR files have been read for their curve, so pictures redraw with the right input. */
    var colourProbes by mutableIntStateOf(0)
        private set

    /** Reads, in the background, whether each HDR file is PQ or HLG. */
    private fun probeColours() {
        val list = assets.values.filter { it.hdr }
        if (list.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            for (a in list) ColorSpaces.probe(app, a, originalOf(a))
            withContext(Dispatchers.Main) { colourProbes++ }
        }
    }

    /** Marks clip [clipId] as shot in [space] (null: read it from the file). One undo step. */
    fun setClipSpace(clipId: Long, space: String?) {
        val l = locate(clipId) ?: return
        if (l.clip.cs == space) return
        commit(tracks.map { t -> if (t.clips.none { it.id == clipId }) t else t.copy(clips = t.clips.map { if (it.id == clipId) it.copy(cs = space) else it }) })
    }

    /**
     * How a picture of [c] is colour managed in the preview. [native]: the view shows the original file; otherwise it
     * shows the scrub proxy ([scrub]) or the edit proxy. Proxies of HDR clips are HDR too where the phone could make them
     * so (their names end in "h"); otherwise they were tone-mapped to Rec.709 and come in as Rec.709.
     */
    /** How much of the Color page the controls take (the rest is scope or timeline), moved by the handle between them. */
    var controlsFraction by mutableFloatStateOf(0.8f)

    /** The Secondaries palette: which one is being worked on, whether it is shown (Highlight), picking a colour, and open. */
    var secondaryEdit by mutableIntStateOf(0)
    var secondaryHighlight by mutableStateOf(false)
    var pickingColour by mutableStateOf(false)
    var secondaryOverlay by mutableStateOf(false)

    /**
     * The colour at ([x], [y]) of the picture (0..1, y down) becomes what the secondary being worked on selects: its hue,
     * with saturation and luminance ranges round it.
     */
    fun pickColourAt(x: Float, y: Float) {
        pickingColour = false
        val rgb = scopes.sample(x, y) ?: return
        val l = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
        val cb = (rgb[2] - l) / 1.8556f; val cr = (rgb[0] - l) / 1.5748f
        val mx = maxOf(rgb[0], rgb[1], rgb[2]); val mn = minOf(rgb[0], rgb[1], rgb[2])
        val sat = if (mx > 1e-5f) ((mx - mn) / mx).coerceIn(0f, 1f) else 0f
        var hue = (kotlin.math.atan2(cr, cb + 1e-9f) / (2 * Math.PI.toFloat()) - Curves.HUE0 + 1f) % 1f
        if (hue < 0f) hue += 1f
        val i = secondaryEdit
        gradeOnce { g ->
            g.copy(secondaries = g.secondaries.mapIndexed { k, s ->
                if (k != i) s else s.copy(qualify = true, qualifier = s.qualifier.copy(
                    useHue = sat > 0.05f, hueCentre = hue, hueWidth = 0.05f, useSat = true, satLo = (sat - 0.25f).coerceAtLeast(0f), satHi = (sat + 0.35f).coerceAtMost(1f),
                    useLum = true, lumLo = (l - 0.3f).coerceAtLeast(0f), lumHi = (l + 0.3f).coerceAtMost(1f),
                ))
            })
        }
    }

    /** The HDR palette's zone view: the picture painted by zone. */
    var zoneView by mutableStateOf(false)

    /** Before/after wipe on the preview: where the split is (0..1 across), or -1 for none. */
    var wipe by mutableFloatStateOf(-1f)

    /** Switches a layer of the clip being graded on or off (a long press on its card). One undo step. */
    internal fun toggleLayer(l: com.graden.editor.ui.Layer) = gradeOnce { g ->
        when (l) {
            com.graden.editor.ui.Layer.RAW -> g.copy(raw = g.raw.copy(on = !g.raw.on))
            com.graden.editor.ui.Layer.NOISE -> g.copy(noise = g.noise.copy(on = !g.noise.on))
            com.graden.editor.ui.Layer.LENS -> g.copy(lens = g.lens.copy(on = !g.lens.on))
            com.graden.editor.ui.Layer.DEFLICKER -> g.copy(deflicker = g.deflicker.copy(on = !g.deflicker.on))
            com.graden.editor.ui.Layer.CST -> g.copy(cst = g.cst.copy(on = !g.cst.on))
            com.graden.editor.ui.Layer.CORRECTION -> g.copy(correctionOn = !g.correctionOn)
            com.graden.editor.ui.Layer.SECONDARIES -> g.copy(secondaries = g.secondaries.map { it.copy(on = !g.secondaries.any { s -> s.on }) })
            com.graden.editor.ui.Layer.LUTS -> g.copy(lutsOn = !g.lutsOn)
            com.graden.editor.ui.Layer.FILM -> g.copy(film = g.film.copy(on = !g.film.on))
            com.graden.editor.ui.Layer.OUTPUT -> g.copy(limiter = g.limiter.copy(on = !g.limiter.on))
        }
    }

    /** The layers of [c] packed for the preview's shader. */
    fun layersFor(c: Clip?): FloatArray? {
        if (c == null || colorBypass) return null
        val a = assets[c.assetId] ?: return null
        val input = if (a.isImage) ColorSpaces.REC709 else ColorSpaces.inputOf(c, a)
        return LayerPack.pack(c.grade, ColorPipe.workGamma(c, input, meta), yUp = true, wipe = if (colorOpen) wipe else -1f, zoneView = colorOpen && zoneView,
            highlight = if (colorOpen && secondaryOverlay && secondaryHighlight && !pickingColour) secondaryEdit + 1 else 0)
    }

    /** HDR preview chosen by hand; null follows the project (on when it has HDR clips or an HDR output). */
    var hdrChoice by mutableStateOf<Boolean?>(null)

    /** The preview is shown in HDR on this phone's screen right now. */
    val hdrPreview: Boolean
        get() = GradeGl.hdrSupported && (hdrChoice ?: (ColorSpaces.output(meta.colorSpace).hdr || assets.values.any { it.hdr }))

    /**
     * The colour path of a picture of [c] in the preview, as [ColorPipe] packs it. On an HDR screen the preview is
     * Rec.2100 PQ, its highlights rolled off to what the screen can show; otherwise Rec.709.
     */
    /** The width in pixels of the picture the players show for [c]: its playback proxy's, or the original's. */
    fun proxyWidthOf(c: Clip?): Int {
        val a = c?.let { assets[it.assetId] } ?: return 0
        if (a.width <= 0 || a.height <= 0) return 0
        if (a.isImage || nativePlayback || a.id !in playProxies) return a.width
        val short = minOf(a.width, a.height)
        val ss = DeviceProfiler.proxyShortSide(a.tier)
        return if (short <= ss) a.width else a.width * ss / short
    }

    fun cmFor(c: Clip?, native: Boolean, scrub: Boolean = false): FloatArray? {
        colourProbes
        if (c == null) return null
        val a = assets[c.assetId] ?: return null
        val proxy = if (native) null else if (scrub) proxies[a.id] else if (nativePlayback) null else playProxies[a.id]
        val sdrProxy = proxy != null && !proxy.endsWith("h.mp4")
        // An SDR proxy of an HDR clip was tone-mapped to Rec.709 when it was made.
        val input = if (a.isImage || (sdrProxy && a.hdr)) ColorSpaces.REC709 else ColorSpaces.inputOf(c, a)
        val hdr = hdrPreview
        GradeGl.masterNits = meta.masterNits.toFloat()
        syncScopes()
        val dest = if (hdr) ColorSpaces.PQ else ColorSpaces.REC709
        val b = ColorPipe.block(c, input, meta, dest, if (hdr) minOf(meta.masterNits.toFloat(), GradeGl.displayPeak) else 100f, bypass = colorBypass,
            raw = rawBlock(a, if (colorBypass) RawLayer() else c.grade.raw), fullRange = a.fullRange)
        return if (ColorPipe.isOff(b)) null else b
    }

    // ---- RAW ---------------------------------------------------------------------------------------------

    private val rawCals = HashMap<Int, RawCal>()
    private val rawBlocks = HashMap<Int, Pair<RawLayer, FloatArray>>()

    /** The colour calibration of RAW asset [a] (null for other files). */
    fun rawCal(a: MediaAsset): RawCal? {
        val j = a.rawCal ?: return null
        return rawCals.getOrPut(a.id) { RawCal(org.json.JSONObject(j)) }
    }

    /** The raw stage's uniforms for [a] developed as [layer]; null when [a] is not RAW. */
    fun rawBlock(a: MediaAsset, layer: RawLayer): FloatArray? {
        val cal = rawCal(a) ?: return null
        rawBlocks[a.id]?.let { (l, b) -> if (l == layer) return b }
        val b = RawColor.block(cal, layer)
        rawBlocks[a.id] = layer to b
        return b
    }

    // ---- LUTs -------------------------------------------------------------------------------------------

    /** The .cube LUTs imported on this phone, shared by every project. */
    var lutLibrary by mutableStateOf<List<File>>(emptyList())
        private set

    private val lutDir get() = File(getApplication<Application>().filesDir, "luts").apply { mkdirs() }

    fun refreshLuts() {
        lutLibrary = lutDir.listFiles()?.filter { it.extension.equals("cube", true) }?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    /** Copies a .cube into the library (after checking it reads) and puts it on the clip being graded. */
    fun importLut(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    val text = app.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                    CubeLut.parse(text)
                    val name = MediaProbe.displayName(app, uri).substringBeforeLast('.').replace(Regex("[^A-Za-z0-9 ._()-]"), "_").ifEmpty { "LUT" }
                    var out = File(lutDir, "$name.cube")
                    var n = 2
                    while (out.exists()) out = File(lutDir, "$name ($n).cube").also { n++ }
                    out.writeText(text)
                    out
                }.onFailure { android.util.Log.w("Graden", "LUT import failed", it) }.getOrNull()
            }
            if (f == null) {
                tell("That file isn't a 3D .cube LUT")
                return@launch
            }
            refreshLuts()
            applyLut(f)
        }
    }

    /** Puts LUT [f] on the clip being graded (null takes it off). Names with "log" are taken as camera LUTs. */
    /** Adds LUT [f] to the end of the clip's LUT layer, with what it converts to guessed from its name. */
    fun applyLut(f: File?) {
        if (f == null) return
        gradeOnce { g ->
            if (g.luts.size >= GradeTextures.MAX_LUTS) g
            else g.copy(luts = g.luts + LutLayer(f.path, f.nameWithoutExtension, 1f, true, LutLayer.guessTo(f.nameWithoutExtension)))
        }
    }

    fun deleteLut(f: File) {
        f.delete()
        refreshLuts()
    }

    /** How many clips on the timeline use [a]. */
    fun clipsUsing(a: MediaAsset): Int = tracks.sumOf { t -> t.clips.count { it.assetId == a.id } }

    /** Delete from the media box: the file leaves the project, with its clips. */
    fun removeAsset(a: MediaAsset) {
        if (!isBuiltIn(a)) dropAssets(setOf(a.id))
    }

    private fun dropAssets(ids: Set<Int>) {
        if (ids.isEmpty()) return
        proxyBuilder.cancel(ids)
        fun strip(ts: List<Track>) = ts.map { t -> t.copy(clips = t.clips.filter { it.assetId !in ids }) }
        // Undo steps lose those clips too, so no step can bring back a clip whose file is gone.
        val u = undo.map(::strip)
        val r = redo.map(::strip)
        undo.clear(); undo.addAll(u)
        redo.clear(); redo.addAll(r)
        assets = assets - ids
        proxies = proxies - ids
        playProxies = playProxies - ids
        seekables = seekables - ids
        retrying = retrying.filterKeys { it.first !in ids }
        apply(strip(tracks))
        saveHistorySoon()
        save()
    }

    /** Analyses each file into the media pool and makes its proxies, in the import window. Nothing goes on the timeline. */
    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        if (!importOpen) importSession = emptyList()
        importOpen = true
        mediaBoxOpen = false
        val fresh = uris.filter { u -> importQueue.none { it.key == u.toString() && !it.failed } }
        importQueue = importQueue.filterNot { q -> q.failed && fresh.any { it.toString() == q.key } } +
            fresh.map { ImportItem(it.toString(), "Importing…", false) }
        importJobs += viewModelScope.launch {
            for (uri in fresh) {
                val key = uri.toString()
                if (assets.values.any { it.uri == key || it.raw == key }) {
                    importQueue = importQueue.filterNot { it.key == key }
                    continue
                }
                var name = "Clip"
                val asset = withContext(Dispatchers.IO) {
                    runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    name = MediaProbe.displayName(app, uri)
                    if (McRaw.isMcRaw(app, uri, name)) importRaw(uri, key, name)
                    else MediaProbe.probe(app, uri)?.let { if (it.isAudio || it.isImage) it else it.copy(tier = DeviceProfiler.profile(app, uri, it).tier) }
                }
                if (asset == null) {
                    importQueue = importQueue.map { if (it.key == key) ImportItem(key, name, true) else it }
                    continue
                }
                val (bytes, date) = withContext(Dispatchers.IO) { MediaProbe.fileInfo(app, asset.raw?.let(Uri::parse) ?: uri) }
                // Imported now: when the phone doesn't say when it was made, now is when it arrived.
                val a = asset.copy(id = (assets.keys.maxOrNull() ?: 0) + 1, bytes = bytes, dateMs = date.takeIf { it > 0 } ?: System.currentTimeMillis())
                assets = assets + (a.id to a)
                importSession = importSession + a.id
                importQueue = importQueue.filterNot { it.key == key }
                proxyBuilder.enqueue(a, clipByClip = true)
                if (a.hdr) probeColours()
                waves.request(a)
                save()
            }
        }
    }

    /** RAW recordings being developed on import, by their key: how far along (0..1). */
    var rawProgress by mutableStateOf<Map<String, Float>>(emptyMap())
        private set

    /**
     * A MotionCam RAW recording: developed once into its master (see [RawDevelop]), which then stands in for it
     * everywhere; the recording and its colour calibration stay with the asset for the raw stage. Call off the main thread.
     */
    private suspend fun importRaw(uri: Uri, key: String, name: String): MediaAsset? {
        val app = getApplication<Application>()
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        if (!McRaw.available) { tell("RAW isn't supported on this phone"); return null }
        val size = runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        }.getOrDefault(0L)
        val out = RawDevelop.masterFile(app, uri, size)
        val info = runCatching { McRaw.open(app, uri).use { it.info } }.getOrElse {
            android.util.Log.w("McRaw", "can't read $name", it); return null
        }
        if (!out.exists()) {
            main.post { rawProgress = rawProgress + (key to 0f) }
            var last = 0f
            val r = runCatching {
                RawDevelop.develop(app, uri, out, progress = { p -> if (p - last > 0.01f) { last = p; main.post { if (key in rawProgress) rawProgress = rawProgress + (key to p) } } },
                    cancelled = { job?.isActive == false })
            }.onFailure { android.util.Log.w("RawDevelop", "develop failed", it) }.getOrNull()
            main.post { rawProgress = rawProgress - key }
            if (r == null) return null
        }
        val master = Uri.fromFile(out)
        val probed = MediaProbe.probe(app, master) ?: return null
        return probed.copy(name = name, raw = key, rawCal = info.toJson().toString(), tier = DeviceProfiler.profile(app, master, probed).tier)
    }

    /** RAW recordings whose master is being developed again (new decode quality or shading), by asset: how far along. */
    var redeveloping by mutableStateOf<Map<Int, Float>>(emptyMap())
        private set

    /**
     * Develops RAW asset [a]'s master again at [half] resolution and with or without lens [shading]. Its clips keep
     * everything; the new master and its proxies take over once ready.
     */
    fun redevelopRaw(a: MediaAsset, half: Boolean, shading: Boolean) =
        redevelopRaw(a, a.developOptions.copy(half = half, vignette = if (!shading) DevelopOptions.VIGNETTE_OFF else a.developOptions.vignette.coerceAtLeast(DevelopOptions.VIGNETTE_FULL)))

    /** Develops RAW asset [a]'s master again with options [o] (the MCRAW panel's Develop section). */
    fun redevelopRaw(a: MediaAsset, o: DevelopOptions) {
        val rawUri = a.raw?.let(Uri::parse) ?: return
        val half = o.half; val shading = o.shading
        if (a.id in redeveloping || a.developOptions == o) return
        val app = getApplication<Application>()
        redeveloping = redeveloping + (a.id to 0f)
        viewModelScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                val size = runCatching {
                    app.contentResolver.query(rawUri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
                }.getOrDefault(0L).let { if (it == 0L && rawUri.scheme == "file") File(rawUri.path!!).length() else it }
                val out = RawDevelop.masterFile(app, rawUri, size, o)
                var last = 0f
                val ok = out.exists() || runCatching {
                    RawDevelop.develop(app, rawUri, out, progress = { p -> if (p - last > 0.01f) { last = p; main.post { if (a.id in redeveloping) redeveloping = redeveloping + (a.id to p) } } },
                        cancelled = { false }, opts = o) != null
                }.onFailure { android.util.Log.w("RawDevelop", "develop failed", it) }.getOrDefault(false)
                if (!ok) null
                else MediaProbe.probe(app, Uri.fromFile(out))?.let { p ->
                    a.copy(uri = Uri.fromFile(out).toString(), width = p.width, height = p.height, durationUs = p.durationUs, fps = p.fps,
                        hasAudio = p.hasAudio, rawHalf = half, rawShading = shading, rawDev = o.toJson().toString(), tier = DeviceProfiler.profile(app, Uri.fromFile(out), p).tier)
                }
            }
            redeveloping = redeveloping - a.id
            if (fresh == null) { tell("Couldn't develop the RAW again"); return@launch }
            val id = a.id
            proxyBuilder.cancel(setOf(id))
            assets = assets + (id to fresh)
            proxies = proxies - id
            playProxies = playProxies - id
            seekables = seekables - id
            proxyBuilder.enqueue(fresh)
            syncLayers(true)
            save()
            confirmTick++
        }
    }

    fun dismissFailed(key: String) {
        importQueue = importQueue.filterNot { it.key == key }
    }

    /** Tap on a media card: video goes after the last clip on V0, audio to the first audio lane at the playhead. */
    fun addAsset(a: MediaAsset) {
        val clip = Clip(nextClipId++, a.id, 0L, if (a.isImage) photoUs else a.durationUs)
        if (a.isAudio) {
            val t = tracks.filter { !it.video && it.id !in lockedTracks }.minByOrNull { it.id }
            commit(insert(tracks, clip, t?.id ?: NEW_AUDIO, false, playheadUs))
        } else if (V0 !in lockedTracks) {
            commit(insert(tracks, clip, V0, true, tracks.first { it.id == V0 }.endUs))
        } else return
        selectedClipId = clip.id
    }

    /**
     * Which lane a clip of the given kind lands on when the finger is over [laneKey]: a track id,
     * NEW_VIDEO for the space above the top video layer, or NEW_AUDIO for the space below the last lane.
     * [exceptClip] is the clip being moved, if any.
     */
    private fun targetLane(video: Boolean, laneKey: Int, exceptClip: Long?): Int {
        val lane = tracks.firstOrNull { it.id == laneKey }
        // Rule 5: with no other video anywhere, video can only go on V0.
        val noOtherVideo = tracks.none { t -> t.pictures && t.clips.any { it.id != exceptClip } }
        return when {
            !video -> if (lane != null && !lane.video && lane.id !in lockedTracks) lane.id else NEW_AUDIO
            noOtherVideo -> V0
            lane != null && lane.pictures && lane.id !in lockedTracks -> lane.id
            // Over the audio lanes or below them: the nearest video layer is the base.
            laneKey == NEW_AUDIO || (lane != null && !lane.pictures) -> V0
            else -> NEW_VIDEO
        }
    }

    /** A media item is being dragged over lane [laneKey] (null when outside the timeline) with its left edge at [timeUs]. */
    fun hoverDrop(a: MediaAsset, laneKey: Int?, timeUs: Long, spanUs: Long = a.durationUs) {
        if (laneKey == null) {
            clearDrop()
            return
        }
        val target = targetLane(!a.isAudio, laneKey, null)
        if (target in lockedTracks) {
            clearDrop()
            return
        }
        drop = slot(target, timeUs, spanUs, null)
    }

    /** The landing spot on [target] for a clip wanting to start at [wantUs]: snapped, then moved clear of other clips. */
    private fun slot(target: Int, wantUs: Long, durationUs: Long, exceptClip: Long?): DropTarget {
        if (target == V0) { guide(null); return cut(wantUs, durationUs, setOfNotNull(exceptClip)) }
        val others = (tracks.firstOrNull { it.id == target }?.clips ?: emptyList()).filter { it.id != exceptClip }
        val raw = wantUs.coerceAtLeast(0L)
        val snapped = snap(raw, durationUs, exceptClip)
        // Tick when entering a different lane or clicking onto a different snap edge.
        val slotId = if (snapped != raw) snapped else -1L
        if (target != lastDropLane) hapticTick++
        lastDropLane = target
        lastDropSlot = slotId
        val (start, push) = landing(others, snapped, durationUs)
        if (push != null && push.second > 0L && (lastPushFrom != push.first)) hapticTick++
        lastPushFrom = push?.first ?: -1L
        return DropTarget(target, start, durationUs, pushFromUs = push?.first ?: 0L, pushUs = push?.second ?: 0L)
    }

    private var lastPushFrom = -1L

    /**
     * Where a clip of [durationUs] dropped with its start at [wantUs] lands on a free lane, among [others]: in the
     * gap it was dropped in (over a clip, the gap on the side of that clip it is nearer to). If it fits there it is
     * kept inside that gap; if the gap is too small, it goes at the start of the gap and the clips after it move
     * along by what is missing, returned as (from, by).
     */
    private fun landing(others: List<Clip>, wantUs: Long, durationUs: Long): Pair<Long, Pair<Long, Long>?> {
        val sorted = others.sortedBy { it.startUs }
        val s = wantUs.coerceAtLeast(0L)
        // The clip boundary the gap starts after (index of the first clip to the right of the gap).
        var next = sorted.indexOfFirst { it.endUs > s }
        if (next >= 0) {
            val c = sorted[next]
            // Over a clip: whichever side of it the clip being dropped mostly is.
            if (s >= c.startUs && s + durationUs / 2 > c.startUs + c.durationUs / 2) next += 1
        } else next = sorted.size
        val gapStart = if (next == 0) 0L else sorted[next - 1].endUs
        val gapEnd = sorted.getOrNull(next)?.startUs ?: Long.MAX_VALUE
        if (gapEnd - gapStart >= durationUs) return s.coerceIn(gapStart, gapEnd - durationUs) to null
        return gapStart to (gapEnd to durationUs - (gapEnd - gapStart))
    }

    /** Rule 2: the cut on V0 nearest to [wantUs], as an insertion point. */
    private fun cut(wantUs: Long, durationUs: Long, exceptIds: Set<Long>): DropTarget {
        val v0 = tracks.first { it.id == V0 }.clips
        // The clip being moved, or the run of clips of a group being moved together (they sit side by side on V0).
        val own = v0.filter { it.id in exceptIds }.sortedBy { it.startUs }
        val ownStart = own.firstOrNull()?.startUs ?: 0L
        val ownLen = own.sumOf { it.durationUs }
        val rest = v0.filter { it.id !in exceptIds }
        // Measure against V0 as it will be without the clips being moved.
        val t = when {
            own.isEmpty() -> wantUs
            wantUs >= ownStart + ownLen -> wantUs - ownLen
            wantUs > ownStart -> ownStart
            else -> wantUs
        }.coerceAtLeast(0L)
        var at = 0L
        var index = rest.size
        for ((i, c) in rest.withIndex()) {
            if (t < at + c.durationUs / 2) {
                index = i
                break
            }
            at += c.durationUs
        }
        val cutUs = rest.take(index).sumOf { it.durationUs }
        if (V0 != lastDropLane || index.toLong() != lastDropSlot) hapticTick++
        lastDropLane = V0
        lastDropSlot = index.toLong()
        // Shown where that cut is now: after the moved clip's footprint if the cut lies beyond it.
        val shown = cutUs + if (own.isNotEmpty() && index > v0.indexOf(own.first())) ownLen else 0L
        return DropTarget(V0, shown, durationUs, index)
    }

    /** V0 with [clip] put into cut [index] (taking it out first if it is already there), packed from zero. */
    private fun insertV0(ts: List<Track>, clip: Clip, index: Int): List<Track> = ts.map { t ->
        if (t.id != V0) t else {
            val rest = t.clips.filter { it.id != clip.id }.sortedBy { it.startUs }.toMutableList()
            rest.add(index.coerceIn(0, rest.size), clip)
            t.copy(clips = pack(rest))
        }
    }

    private fun pack(ordered: List<Clip>): List<Clip> {
        var at = 0L
        return ordered.map { c -> c.copy(startUs = at).also { at += c.durationUs } }
    }

    /**
     * Rule 7: V0 grew or shrank by [deltaUs] at [fromUs]. Clips on the other unlocked lanes that start at or
     * after that point move with it, re-seated in order so a shift can never make two overlap.
     */
    private fun ripple(ts: List<Track>, fromUs: Long, deltaUs: Long): List<Track> = if (deltaUs == 0L) ts else ts.map { t ->
        if (t.id == V0 || t.id in lockedTracks) t
        else {
            var floor = 0L
            t.copy(clips = t.clips.sortedBy { it.startUs }.map { c ->
                val moved = if (c.startUs >= fromUs) c.startUs + deltaUs else c.startUs
                c.copy(startUs = maxOf(moved, floor)).also { floor = it.endUs }
            })
        }
    }

    fun clearDrop() {
        guide(null)
        drop = null
        lastDropLane = Int.MIN_VALUE
        lastDropSlot = -1L
        lastPushFrom = -1L
    }

    // ---- picking several files in the media box ---------------------------------------------------------

    /** The media box is in "select" mode: tapping a file picks it (and again un-picks it) instead of opening it. */
    var mediaSelecting by mutableStateOf(false)
    /** The files picked, in the order they were picked (that is the order they go onto the timeline). */
    var mediaPicked by mutableStateOf<List<Int>>(emptyList())
        private set

    fun chooseSelecting(on: Boolean) {
        mediaSelecting = on
        if (!on) mediaPicked = emptyList()
    }
    fun togglePick(a: MediaAsset) {
        mediaPicked = if (a.id in mediaPicked) mediaPicked - a.id else mediaPicked + a.id
    }
    fun pickAll(list: List<MediaAsset>) { mediaPicked = (mediaPicked + list.map { it.id }).distinct() }
    fun clearPicks() { mediaPicked = emptyList() }
    /** The picked files that are still in the project, in picked order. */
    fun pickedAssets(): List<MediaAsset> = mediaPicked.mapNotNull { assets[it] }

    /** Puts every picked file one after another at the end of the timeline, then leaves select mode. */
    fun addPicked() {
        val list = pickedAssets()
        if (list.isEmpty()) return
        addAssets(list)
        chooseSelecting(false)
    }

    /** Every file that has a clip on the timeline (a reversed copy counts for the file it was made from). */
    fun usedAssetIds(): Set<Int> {
        val out = HashSet<Int>()
        for (t in tracks) for (c in t.clips) {
            out.add(c.assetId)
            assets[c.assetId]?.reverseOf?.takeIf { it >= 0 }?.let { out.add(it) }
        }
        return out
    }

    /**
     * Several files dropped together at the spot [drop] shows: on V0 they go in as consecutive cuts, in order, and what
     * follows moves along by all of them; on another lane they go one after another from the spot.
     */
    fun dropAssetGroup(list: List<MediaAsset>) {
        if (list.size < 2) { list.firstOrNull()?.let { dropAsset(it) }; return }
        val d = drop ?: return
        clearDrop()
        confirmTick++
        fun clipOf(a: MediaAsset) = Clip(nextClipId++, a.id, 0L, if (a.isImage && a.durationUs <= 0L) photoUs else a.durationUs)
        val lead = list.first()
        val same = list.filter { it.isAudio == lead.isAudio }
        val rest = list.filter { it.isAudio != lead.isAudio }
        val clips = same.map(::clipOf)
        var ts = tracks
        if (d.trackId == V0) {
            clips.forEachIndexed { i, c -> ts = insertV0(ts, c, d.index + i) }
            ts = ripple(ts, d.startUs, clips.sumOf { it.durationUs })
        } else {
            ts = pushed(ts, d, null)
            var at = d.startUs
            for (c in clips) { ts = insert(ts, c, d.trackId, !lead.isAudio, at); at += c.durationUs }
        }
        // Files of the other kind (sound among pictures, or the reverse) go where a single tap would put them.
        var last = clips.lastOrNull()?.id
        for (a in rest) {
            val c = clipOf(a)
            ts = if (a.isAudio) {
                val t = ts.filter { !it.video && it.id !in lockedTracks }.minByOrNull { it.id }
                insert(ts, c, t?.id ?: NEW_AUDIO, false, d.startUs)
            } else if (V0 !in lockedTracks) insert(ts, c, V0, true, ts.first { it.id == V0 }.endUs) else ts
            last = c.id
        }
        commit(ts)
        selectedClipId = last
    }

    fun dropAsset(a: MediaAsset) {
        val d = drop ?: return
        clearDrop()
        confirmTick++
        val clip = Clip(nextClipId++, a.id, 0L, a.durationUs)
        if (d.trackId == V0) commit(ripple(insertV0(tracks, clip, d.index), d.startUs, clip.durationUs))
        else commit(insert(pushed(tracks, d, null), clip, d.trackId, !a.isAudio, d.startUs))
        selectedClipId = clip.id
    }

    /** The clips a drop makes room for, moved along on their lane (not [except], the clip being moved). */
    private fun pushed(ts: List<Track>, d: DropTarget, except: Long?): List<Track> = if (d.pushUs <= 0L) ts else ts.map { t ->
        if (t.id != d.trackId) t
        else t.copy(clips = t.clips.map { c -> if (c.id != except && c.startUs >= d.pushFromUs) c.copy(startUs = c.startUs + d.pushUs) else c })
    }

    /** Puts [clip] on track [trackId] (creating it for NEW_VIDEO / NEW_AUDIO) at the first free spot from [startUs]. */
    private fun insert(ts: List<Track>, clip: Clip, trackId: Int, video: Boolean, startUs: Long): List<Track> {
        val list = ts.toMutableList()
        var i = list.indexOfFirst { it.id == trackId }
        if (i < 0) {
            // A new video layer goes on top of the existing ones; a new audio lane at the bottom of the stack.
            i = if (video) list.indexOfLast { it.pictures } + 1 else 0
            list.add(i, Track(nextTrackId++, video, emptyList(), nextName(video, list)))
        }
        val t = list[i]
        val others = t.clips.filter { it.id != clip.id }
        list[i] = t.copy(clips = others + clip.copy(startUs = freeStart(others, startUs, clip.durationUs)))
        return list
    }

    /** Rule 5: first position at or after [desired] where a clip of [durationUs] fits between [others]. */
    private fun freeStart(others: List<Clip>, desired: Long, durationUs: Long): Long {
        var s = desired.coerceAtLeast(0L)
        for (c in others.sortedBy { it.startUs }) if (s < c.endUs && s + durationUs > c.startUs) s = c.endUs
        return s
    }

    /** Pulls [startUs] onto a nearby edge (timeline start, playhead, other clips) by either end of the clip. */
    private fun snap(startUs: Long, durationUs: Long, excludeId: Long?, excludeIds: Set<Long> = emptySet()): Long {
        if (!snapEnabled || pxPerSec <= 0f) { guide(null); return startUs }
        var best = startUs
        var bestEdge: Long? = null
        var bestDistance = (snapPx / pxPerSec * 1e6f).toLong()
        // What of the clip can catch: its two ends, and any beat marked in it.
        val own = excludeId?.let(::locate)?.clip
        val parts = listOf(0L, durationUs) + (own?.beatTimes?.map { it - own.startUs } ?: emptyList())
        fun consider(edge: Long) {
            for (part in parts) {
                val candidate = edge - part
                val d = abs(candidate - startUs)
                if (candidate >= 0 && d < bestDistance) {
                    bestDistance = d
                    best = candidate
                    bestEdge = edge
                }
            }
        }
        consider(0L)
        consider(playheadUs)
        for (t in tracks) for (c in t.clips) if (c.id != excludeId && c.id !in excludeIds) {
            consider(c.startUs)
            consider(c.endUs)
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        guide(bestEdge)
        return best
    }

    // ---- editing -------------------------------------------------------------------

    private fun withClip(clipId: Long, f: (Clip) -> List<Clip>): List<Track> =
        tracks.map { t -> if (t.clips.none { it.id == clipId }) t else t.copy(clips = t.clips.flatMap { if (it.id == clipId) f(it) else listOf(it) }) }

    /** What is selected, which decides which tools and pages make sense to offer. */
    enum class Selection { NONE, VIDEO, SILENT_VIDEO, PICTURE, AUDIO, CAPTION }

    val selection: Selection
        get() {
            val l = selectedClipId?.let(::locate) ?: return Selection.NONE
            if (l.clip.isCaption) return Selection.CAPTION
            val a = assets[l.clip.assetId] ?: return Selection.NONE
            return when {
                tracks.firstOrNull { it.id == l.trackId }?.video != true -> Selection.AUDIO
                a.isImage -> Selection.PICTURE
                a.hasAudio -> Selection.VIDEO
                else -> Selection.SILENT_VIDEO
            }
        }

    /** The clip [split] would cut: the selected one if the playhead is inside it, otherwise the picture on top there. */
    private fun splitTarget(): Located? {
        val sel = selectedClipId?.let(::locate)?.takeIf { playheadUs > it.startUs && playheadUs < it.clip.endUs }
        val target = sel ?: topVideoAt(playheadUs) ?: return null
        val local = playheadUs - target.clip.startUs
        return target.takeIf { it.trackId !in lockedTracks && local >= MIN_CLIP_US && local <= it.clip.durationUs - MIN_CLIP_US }
    }

    /** False when the playhead is in a gap, on a locked lane, or too close to a clip's edge to leave two usable pieces. */
    val canSplit: Boolean get() = splitTarget() != null

    fun split() {
        val target = splitTarget() ?: return
        val c = target.clip
        val local = playheadUs - c.startUs
        val (left, right) = halves(c, local)
        commit(withClip(c.id) { listOf(left, right) })
        selectedClipId = right.id
    }

    /** [c] cut in two [local] into it. */
    private fun halves(c: Clip, local: Long): Pair<Clip, Clip> {
        // Both pieces keep the placement and sound; arrival effects stay with the left piece, departure ones go right.
        val cutSrc = c.srcAt(local)
        // A ramp is cut too: each piece keeps the speeds it had over its own part of the source.
        val u = (cutSrc - c.inUs).toFloat() / c.srcLenUs.coerceAtLeast(1L)
        fun part(a: Float, b: Float) = Ramp.slice(c.ramp, a, b)
        val right = c.copy(id = nextClipId++, inUs = cutSrc, startUs = c.startUs + local, transition = null, animIn = null, snd = c.snd.copy(fadeInUs = 0L), ramp = part(u, 1f))
        return c.copy(outUs = cutSrc, animOut = null, snd = c.snd.copy(fadeOutUs = 0L), ramp = part(0f, u)) to right
    }

    // ---- speed ramps ---------------------------------------------------------------------------------------------------

    /** Sets the selected clip's speed curve (empty: back to one speed), keeping where it starts; one undo step. */
    fun setRamp(r: List<Float>, live: Boolean = false) {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks || l.clip.isCaption || assets[l.clip.assetId]?.isImage == true) return
        val old = l.clip
        var nc = old.copy(ramp = if (Ramp.isFree(r)) r else r.map { it.coerceIn(0.1f, 10f) })
        // The average speed, which the rest of the editor reads where it only needs a rough figure.
        nc = if (r.isEmpty()) nc.copy(speed = 1f) else nc.copy(speed = (nc.srcLenUs.toFloat() / nc.durationUs.coerceAtLeast(1L)).coerceIn(0.1f, 10f))
        // What comes after it on its lane moves with its new end, so nothing overlaps.
        val delta = nc.endUs - old.endUs
        val ts = tracks.map { t ->
            if (t.id != l.trackId) t
            else t.copy(clips = t.clips.map { x -> if (x.id == old.id) nc else if (x.startUs >= old.endUs) x.copy(startUs = x.startUs + delta) else x })
        }
        if (live) { if (canvasBefore == null) canvasBefore = tracks; tracks = ts } else commit(ts)
    }

    /** The speed curve sheet is open. */
    var rampOpen by mutableStateOf(false)
    fun openRamp() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.clip.isCaption || assets[l.clip.assetId]?.isImage == true) return
        pause(); rampOpen = true
    }

    fun rampEditEnd() {
        val before = canvasBefore ?: return
        canvasBefore = null
        if (before != tracks) { pushUndo(before); apply(tracks) }
    }

    // ---- beats ------------------------------------------------------------------------------------------------------

    /** A beat as it lies on the timeline: the clip it belongs to, its source time there, and its number, counted along the whole timeline. */
    class Beat(val clipId: Long, val srcUs: Long, val timeUs: Long, val n: Int)

    /** Every beat on the timeline in order, by clip. Numbers follow time, so a clip moved between others renumbers them. */
    val beats: Map<Long, List<Beat>> by androidx.compose.runtime.derivedStateOf {
        val all = ArrayList<Triple<Long, Long, Long>>()
        for (t in tracks) for (c in t.clips) for (b in c.beats) if (b >= c.inUs && b < c.outUs) all += Triple(c.startUs + c.localOfSrc(b), c.id, b)
        all.sortWith(compareBy({ it.first }, { it.second }))
        var n = 0
        var last = Long.MIN_VALUE
        // Two at the very same moment (a sound and its copy) are one beat, with one number.
        all.map { (at, id, src) -> if (at - last > 2_000L || n == 0) { n++; last = at }; Beat(id, src, at, n) }.groupBy { it.clipId }
    }

    /** All of them in order. */
    val beatList: List<Beat> by androidx.compose.runtime.derivedStateOf { beats.values.flatten().sortedWith(compareBy({ it.timeUs }, { it.clipId })) }

    fun beatsClip(): Clip? = beatsClipId?.let(::locate)?.clip

    fun canBeat(c: Clip): Boolean = !c.isCaption && assets[c.assetId]?.let { it.hasAudio || it.isAudio } == true

    fun openBeats(id: Long? = selectedClipId) {
        val c = id?.let(::locate)?.clip ?: return
        if (!canBeat(c)) return
        canvasEditEnd()
        pause()
        actionClipId = null
        assets[c.assetId]?.let { waves.request(it) }
        beatsClipId = c.id
        selectedClipId = c.id
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
    }

    fun closeBeats() {
        autoBeatsCancel = true
        if (isPlaying) pause()
        choosePlayRate(1f)
        beatsClipId = null
    }

    fun choosePlayRate(r: Float) {
        playRate = r
        layers.values.forEach { it.rate = r }
    }

    /** Plays the clip being marked, from the playhead (from its start again at its end), and stops at its end. */
    fun playBeats() {
        if (isPlaying) { pause(); return }
        val c = beatsClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs - 60_000L) seek(c.startUs)
        togglePlay()
        stopAtUs = c.endUs
    }

    /** The marked clip's beat right at the playhead, if there is one. */
    fun beatHere(): Beat? {
        val id = beatsClipId ?: return null
        val reach = (600_000f / meta.fps).toLong().coerceAtLeast(12_000L)
        return beats[id]?.minByOrNull { abs(it.timeUs - playheadUs) }?.takeIf { abs(it.timeUs - playheadUs) <= reach }
    }

    /** Marks a beat at the playhead, also while playing. */
    fun addBeat() {
        val c = beatsClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs) return
        val src = c.srcAt(playheadUs - c.startUs)
        // A finger that bounces does not leave two.
        if (c.beats.any { abs(it - src) < 40_000L * c.speed }) return
        setBeats(c.id, (c.beats + src).sorted())
    }

    fun removeBeat(clipId: Long, srcUs: Long) {
        val c = locate(clipId)?.clip ?: return
        if (srcUs in c.beats) setBeats(clipId, c.beats - srcUs)
    }

    /** Takes away every beat the clip plays (those trimmed out of view stay). */
    fun clearBeats() {
        val c = beatsClip() ?: return
        setBeats(c.id, c.beats.filter { it !in c.inUs until c.outUs })
    }

    /** One undo step, without stopping or reloading anything that plays. */
    private fun setBeats(id: Long, list: List<Long>) {
        if (locate(id)?.trackId in lockedTracks || locate(id)?.clip?.beats == list) return
        pushUndo(tracks)
        tracks = withClip(id) { listOf(it.copy(beats = list)) }
        canUndo = true
        canRedo = false
        hapticTick++
        save()
    }

    fun jumpBeat(forward: Boolean) {
        val list = beatsClipId?.let { beats[it] } ?: return
        (if (forward) list.firstOrNull { it.timeUs > playheadUs + 4_000 } else list.lastOrNull { it.timeUs < playheadUs - 4_000 })?.let { seek(it.timeUs) }
    }

    /** The beats of the clip being marked are being found by themselves. */
    var autoBeatsBusy by mutableStateOf(false)
        private set
    @Volatile private var autoBeatsCancel = false

    /**
     * Finds the beats of the clip's sound by itself (see [BeatDetector]) and marks them, in place of those marked in what
     * the clip plays; the beats trimmed out of view stay. One undo step takes them away again.
     */
    fun autoBeats() {
        val c = beatsClip() ?: return
        val a = assets[c.assetId] ?: return
        if (autoBeatsBusy) return
        if (locate(c.id)?.trackId in lockedTracks) { say("This lane is locked"); return }
        val id = c.id
        val from = c.inUs
        val to = c.outUs
        if (to - from < 3_000_000L) { say("Too short to find a beat in"); return }
        autoBeatsBusy = true
        autoBeatsCancel = false
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { BeatDetector.detect(getApplication<Application>(), android.net.Uri.parse(a.uri), from, to) { autoBeatsCancel } }.getOrNull()
            }
            autoBeatsBusy = false
            if (autoBeatsCancel) return@launch
            val cur = locate(id)?.clip ?: return@launch
            if (r == null) { say("Couldn't find a steady beat in this sound"); return@launch }
            setBeats(id, (cur.beats.filter { it !in from until to } + r.beatsUs).sorted())
            say("${r.beatsUs.size} beats · ${if (r.bpm % 1f == 0f) r.bpm.toInt().toString() else "%.1f".format(r.bpm)} BPM")
        }
    }

    // ---- voice-over --------------------------------------------------------------------------------------------------

    /** A voice-over is being recorded. */
    var voiceRecording by mutableStateOf(false)
        private set

    /** How long it has been recording, in ms. */
    var voiceElapsedMs by mutableStateOf(0L)
        private set

    private var voice: VoiceRecorder? = null
    private var voiceStartUs = 0L
    private var voiceStartedAt = 0L

    /**
     * Records the microphone while the timeline plays from the playhead, so the person can speak to the picture; the
     * recording lands on a lane of its own at the place it began (see [stopVoice]). The permission is asked for by the
     * screen before this is called.
     */
    fun startVoice() {
        if (voiceRecording) return
        pause()
        val r = VoiceRecorder(getApplication())
        if (!r.start()) { say("Couldn't open the microphone"); return }
        voice = r
        voiceStartUs = playheadUs
        voiceStartedAt = android.os.SystemClock.elapsedRealtime()
        voiceElapsedMs = 0L
        voiceRecording = true
        hapticTick++
        if (playheadUs < totalUs) togglePlay()
        viewModelScope.launch {
            while (voiceRecording) {
                voiceElapsedMs = android.os.SystemClock.elapsedRealtime() - voiceStartedAt
                kotlinx.coroutines.delay(200)
            }
        }
    }

    /** Stops the recording and puts it on a new audio lane where it began. One undo step takes it away again. */
    fun stopVoice() {
        if (!voiceRecording) return
        voiceRecording = false
        if (isPlaying) pause()
        val f = voice?.stop()
        voice = null
        val at = voiceStartUs
        if (f == null) { say("Too short, nothing was recorded"); return }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val uri = android.net.Uri.fromFile(f)
            val probed = withContext(Dispatchers.IO) { MediaProbe.probe(app, uri) }
            if (probed == null || probed.durationUs <= 0L) { say("Couldn't read the recording"); return@launch }
            val (bytes, date) = withContext(Dispatchers.IO) { MediaProbe.fileInfo(app, uri) }
            val n = assets.values.count { it.name.startsWith("Voice over") } + 1
            val a = probed.copy(id = (assets.keys.maxOrNull() ?: 0) + 1, name = "Voice over $n", bytes = bytes, dateMs = date.takeIf { it > 0 } ?: System.currentTimeMillis())
            assets = assets + (a.id to a)
            waves.request(a)
            val clip = Clip(nextClipId++, a.id, 0L, a.durationUs)
            commit(insert(tracks, clip, NEW_AUDIO, false, at))
            selectedClipId = clip.id
            confirmTick++
            save()
            say("Voice over added")
        }
    }

    // ---- clean up speech -----------------------------------------------------------------------------------------------

    /** The Clean up sheet is open. */
    var cleanOpen by mutableStateOf(false)
        private set
    var cleanBusy by mutableStateOf(false)
        private set
    var cleanProgress by mutableStateOf(0f)
        private set
    /** What the sheet says: why nothing was done, or what was. */
    var cleanMessage by mutableStateOf<String?>(null)
        private set
    @Volatile private var cleanCancel = false

    fun openClean() {
        val l = selectedClipId?.let(::locate) ?: return
        val a = assets[l.clip.assetId] ?: return
        if (l.clip.isCaption || !(a.hasAudio || a.isAudio)) return
        pause()
        cleanMessage = null
        cleanProgress = 0f
        cleanOpen = true
    }

    fun closeClean() {
        if (cleanBusy) { cleanCancel = true; SpeechCleaner.cancel() }
        cleanBusy = false
        cleanOpen = false
    }

    /**
     * Cuts the silences between sentences and/or the filler words out of the selected clip and closes the gaps (see
     * [SpeechCleaner]). The clip becomes several pieces, joined by 8 ms fades so the cuts do not click; one undo step
     * puts it back whole.
     */
    fun cleanSpeech(silence: Boolean, minGapMs: Int, fillers: Boolean) {
        if (cleanBusy) return
        val l = selectedClipId?.let(::locate) ?: return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (l.trackId in lockedTracks) { cleanMessage = "This lane is locked"; return }
        if (c.speed != 1f || c.ramp.isNotEmpty()) { cleanMessage = "Not for a clip with a speed change yet"; return }
        if (!silence && !fillers) { cleanMessage = "Choose what to remove"; return }
        val id = c.id
        val uri = a.uri
        val from = c.inUs
        val to = c.outUs
        val start = c.startUs
        cleanBusy = true
        cleanProgress = 0f
        cleanMessage = null
        cleanCancel = false
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { SpeechCleaner.plan(getApplication<Application>(), uri, from, to, silence, minGapMs * 1000L, fillers, { cleanProgress = it }) }
            }
            cleanBusy = false
            if (cleanCancel) return@launch
            val err = r.exceptionOrNull()
            if (err != null) { cleanMessage = err.message ?: "Couldn't listen to this clip"; return@launch }
            val plan = r.getOrNull() ?: return@launch
            val cur = locate(id)?.clip
            if (cur == null || cur.inUs != from || cur.outUs != to || cur.startUs != start) { cleanMessage = "The clip changed meanwhile, try again"; return@launch }
            if (plan.cuts.isEmpty()) {
                cleanMessage = if (fillers && !silence) "No filler words found (Whisper may have left them out)" else "Nothing to remove"
                return@launch
            }
            val removed = applyCuts(id, plan.cuts)
            if (removed <= 0L) { cleanMessage = "Nothing to remove"; return@launch }
            cleanOpen = false
            val parts = ArrayList<String>()
            if (plan.silenceUs > 0L) parts += "silences"
            if (plan.fillers > 0) parts += "${plan.fillers} filler word${if (plan.fillers == 1) "" else "s"}"
            say("Removed %.1f s: %s".format(removed / 1_000_000f, parts.joinToString(" and ").ifEmpty { "cuts" }))
        }
    }

    /** [clipId] cut at [cuts] (pairs in its source time, in order and apart) with what is left closed up; returns µs removed. */
    private fun applyCuts(clipId: Long, cuts: List<LongArray>): Long {
        val l = locate(clipId) ?: return 0L
        val c = l.clip
        val keeps = ArrayList<LongArray>()
        var at = c.inUs
        for (cut in cuts) {
            if (cut[0] > at) keeps += longArrayOf(at, cut[0])
            at = maxOf(at, cut[1])
        }
        if (at < c.outUs) keeps += longArrayOf(at, c.outUs)
        if (keeps.isEmpty()) return 0L
        val removed = (c.outUs - c.inUs) - keeps.sumOf { it[1] - it[0] }
        if (removed <= 0L) return 0L
        val join = 8_000L
        val pieces = ArrayList<Clip>()
        var place = c.startUs
        for ((i, k) in keeps.withIndex()) {
            val first = i == 0
            val last = i == keeps.lastIndex
            pieces += c.copy(
                id = if (first) c.id else nextClipId++, inUs = k[0], outUs = k[1], startUs = place,
                transition = if (first) c.transition else null,
                animIn = if (first) c.animIn else null,
                animOut = if (last) c.animOut else null,
                snd = c.snd.copy(fadeInUs = if (first) c.snd.fadeInUs else join, fadeOutUs = if (last) c.snd.fadeOutUs else join),
                beats = c.beats.filter { it >= k[0] && it < k[1] },
            )
            place += k[1] - k[0]
        }
        val ids = pieces.map { it.id }.toSet()
        var ts = tracks.map { t ->
            if (t.id != l.trackId) t
            else t.copy(clips = t.clips.flatMap { x -> if (x.id == c.id) pieces else listOf(x) })
        }
        if (l.trackId == V0) {
            // V0 closes up by itself; what is on the other lanes after each cut moves with it, last cut first.
            for (cut in cuts.asReversed()) ts = ripple(ts, c.startUs + (cut[1] - c.inUs), -(cut[1] - cut[0]))
        } else {
            // On any other lane only what follows on that lane moves.
            ts = ts.map { t ->
                if (t.id != l.trackId) t
                else t.copy(clips = t.clips.map { x -> if (x.id !in ids && x.startUs >= c.endUs) x.copy(startUs = x.startUs - removed) else x })
            }
        }
        commit(ts)
        selectedClipId = c.id
        hapticTick++
        return removed
    }

    // ---- markers -----------------------------------------------------------------------------------------------------

    /** Flags on the timeline (µs), set by a double tap on the playhead's time, also while playing; the magnet catches them. */
    var markers by mutableStateOf<List<Long>>(emptyList())
        private set

    /** Plants a flag at the playhead, or takes away the one there. Does not stop playback. */
    fun toggleMarker() {
        val tol = (1_000_000f / meta.fps).toLong()
        val near = markers.firstOrNull { abs(it - playheadUs) <= tol }
        markers = if (near != null) markers - near else (markers + playheadUs).sorted()
        confirmTick++
        save()
    }

    fun removeMarker(us: Long) { markers = markers - us; save() }
    fun clearMarkers() { markers = emptyList(); save() }

    fun jumpMarker(forward: Boolean) {
        val t = if (forward) markers.firstOrNull { it > playheadUs + 1000 } else markers.lastOrNull { it < playheadUs - 1000 }
        t?.let { seek(it) }
    }

    // ---- freeze frame, save frame ---------------------------------------------------------------------------------

    /** Busy making a freeze frame or saving a frame. */
    var stillBusy by mutableStateOf(false)
        private set

    /**
     * Freeze frame: the frame under the playhead held for [holdUs] as a picture clip, the clip split around it and what
     * follows on its lane moved later. The held frame keeps the clip's place, grade, effects and key.
     */
    /**
     * Freeze frame: the exact frame under the playhead (decoded from the original file at full size, not the proxy)
     * becomes a still of [holdUs] placed right after the end of its clip on the same layer, carrying the clip's grade,
     * place and size. What came after on that layer moves along to make room. The clip itself is left whole.
     */
    fun freezeFrame(holdUs: Long = 1_500_000L) {
        val l = (selectedClipId?.let(::locate)?.takeIf { playheadUs >= it.clip.startUs && playheadUs < it.clip.endUs } ?: topVideoAt(playheadUs)) ?: return
        val a = assets[l.clip.assetId]?.takeIf { !it.isAudio && !it.isImage } ?: return
        if (l.trackId in lockedTracks || stillBusy) return
        pause()
        stillBusy = true
        val app = getApplication<Application>()
        val c = l.clip
        val local = (playheadUs - c.startUs).coerceIn(0L, c.durationUs - 1)
        val src = c.srcAt(local)
        val path = originalOf(a)
        viewModelScope.launch {
            val img = withContext(Dispatchers.IO) {
                runCatching {
                    // The exact decoder first (full size, any format); if it cannot finish in a few seconds (some
                    // decoders never hand the frame over), the system's own reader of the closest frame instead.
                    val t0 = System.nanoTime()
                    val deadline = t0 + 6_000_000_000L
                    val g = ExactFrameGrabber(app)
                    val exact = runCatching { try { g.grab(path, src, a.width, a.height) { System.nanoTime() > deadline } } finally { g.close() } }
                        .onFailure { android.util.Log.w("Freeze", "exact grab failed", it) }.getOrNull()
                    val bmp = exact ?: runCatching {
                        val r = android.media.MediaMetadataRetriever()
                        try {
                            if (path.startsWith("content:") || path.startsWith("file:")) r.setDataSource(app, Uri.parse(path)) else r.setDataSource(path)
                            r.getFrameAtTime(src, android.media.MediaMetadataRetriever.OPTION_CLOSEST)
                        } finally { r.release() }
                    }.onFailure { android.util.Log.w("Freeze", "retriever failed", it) }.getOrNull() ?: return@runCatching null
                    val tGrab = System.nanoTime()
                    val dir = File(app.filesDir, "frames").apply { mkdirs() }
                    // JPEG at full quality: the frame came from 4:2:0 video, so nothing visible is lost, and it is
                    // written in a fraction of the time a lossless PNG of a 4K frame takes (seconds, on a phone).
                    val f = File(dir, "freeze-${System.currentTimeMillis()}.jpg")
                    f.outputStream().buffered(1 shl 16).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }
                    android.util.Log.i("Freeze", "grab ${(tGrab - t0) / 1_000_000} ms (${if (exact != null) "exact" else "retriever"}), write ${(System.nanoTime() - tGrab) / 1_000_000} ms, ${bmp.width}x${bmp.height}")
                    MediaProbe.probe(app, Uri.fromFile(f))?.copy(name = "Freeze frame", dateMs = System.currentTimeMillis())
                }.onFailure { android.util.Log.w("Freeze", "failed", it) }.getOrNull()
            }
            stillBusy = false
            if (img == null) { tell("Couldn't freeze this frame"); return@launch }
            val asset = img.copy(id = (assets.keys.maxOrNull() ?: 0) + 1)
            assets = assets + (asset.id to asset)
            val at = c.endUs
            val frozen = c.copy(id = nextClipId++, assetId = asset.id, inUs = 0L, outUs = holdUs, startUs = at, speed = 1f, ramp = emptyList(), transition = null, animIn = null, animOut = null,
                snd = c.snd.copy(muted = true), stab = null, cinema = null, keys = emptyList(), tf = c.tfAt(local))
            val ts = tracks.map { t ->
                if (t.id != l.trackId) t
                else t.copy(clips = t.clips.map { x -> if (x.id != c.id && x.startUs >= c.endUs) x.copy(startUs = x.startUs + holdUs) else x } + frozen)
            }
            commit(ts)
            selectedClipId = frozen.id
            save()
        }
    }

    /** Saves the frame under the playhead, as the export draws it (every layer, grade, text), to Pictures/Graden. */
    fun saveFrame() {
        if (stillBusy) return
        pause()
        stillBusy = true
        val app = getApplication<Application>()
        val us = playheadUs.coerceIn(0L, (tracks.maxOfOrNull { it.endUs } ?: 1L) - 1)
        val proj = exportProject(ColorSpaces.REC709.name)
        val w = meta.width; val h = meta.height
        val name = meta.name.ifBlank { "Graden" }.replace(Regex("[^A-Za-z0-9 _-]"), "") + " " + timecode(us, meta.fps).replace(':', '.')
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val comp = com.graden.editor.export.Compositor(app, proj, w, h)
                    val bmp = try {
                        check(comp.start(null))
                        comp.render(us, 0L)
                        val buf = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder())
                        comp.readFrame(buf)
                        buf.position(0)
                        val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                        b.copyPixelsFromBuffer(buf)
                        android.graphics.Bitmap.createBitmap(b, 0, 0, w, h, android.graphics.Matrix().apply { preScale(1f, -1f) }, false)
                    } finally { comp.release() }
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/Graden")
                    }
                    val uri = app.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("no media store")
                    app.contentResolver.openOutputStream(uri)!!.use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    true
                }.onFailure { android.util.Log.w("SaveFrame", "failed", it) }.getOrDefault(false)
            }
            stillBusy = false
            tell(if (ok) "Frame saved to Pictures/Graden" else "Couldn't save the frame")
        }
    }

    // ---- remove silence ----------------------------------------------------------------------------------------------

    /**
     * The quiet stretches of clip [id] that Remove silence would cut, in source time: every run below [thresholdDb]
     * (from the waveform's 20 ms peaks) at least [minMs] long, shortened by [padMs] at each end so words keep their
     * breath. Empty while the waveform is still being read.
     */
    fun silences(id: Long, thresholdDb: Float, minMs: Float, padMs: Float): List<LongRange> {
        val c = locate(id)?.clip ?: return emptyList()
        val a = assets[c.assetId] ?: return emptyList()
        val peaks = waves.get(a) ?: run { waves.request(a); return emptyList() }
        val rate = WaveformCache.PEAKS_PER_SEC
        val th = 10f.pow(thresholdDb / 20f) * 255f
        val i0 = (c.inUs * rate / 1_000_000L).toInt().coerceIn(0, peaks.size)
        val i1 = (c.outUs * rate / 1_000_000L).toInt().coerceIn(i0, peaks.size)
        val out = ArrayList<LongRange>()
        val pad = (padMs * 1000).toLong()
        var start = -1
        for (i in i0..i1) {
            val quiet = i < i1 && (peaks[i].toInt() and 0xFF) < th
            if (quiet && start < 0) start = i
            if (!quiet && start >= 0) {
                val s0 = start * 1_000_000L / rate; val s1 = i * 1_000_000L / rate
                // A silence at the very start or end of the clip is cut right to the edge.
                val a0 = if (start <= i0) c.inUs else s0 + pad
                val a1 = if (i >= i1) c.outUs else s1 - pad
                if (s1 - s0 >= (minMs * 1000).toLong() && a1 - a0 > 20_000L) out += a0..a1
                start = -1
            }
        }
        return out
    }

    /** Cuts [silences] out of clip [id]: one undo step. On V0 everything after closes up. Returns how many were cut. */
    fun removeSilences(id: Long, thresholdDb: Float, minMs: Float, padMs: Float): Int {
        val l = locate(id) ?: return 0
        if (l.trackId in lockedTracks) return 0
        val c = l.clip
        val cuts = silences(id, thresholdDb, minMs, padMs)
        if (cuts.isEmpty()) return 0
        // The parts that stay, in source time.
        val keep = ArrayList<Pair<Long, Long>>()
        var from = c.inUs
        for (r in cuts) { if (r.first > from) keep += from to r.first; from = r.last }
        if (c.outUs > from) keep += from to c.outUs
        val pieces = ArrayList<Clip>()
        var at = c.startUs
        for ((k, p) in keep.withIndex()) {
            if (p.second - p.first < MIN_CLIP_US / 2) continue
            val first = k == 0; val last = k == keep.size - 1
            val piece = c.copy(
                id = if (pieces.isEmpty()) c.id else nextClipId++, inUs = p.first, outUs = p.second, startUs = at,
                transition = if (first) c.transition else null, animIn = if (first) c.animIn else null, animOut = if (last) c.animOut else null,
                snd = c.snd.copy(fadeInUs = if (first) c.snd.fadeInUs else 0L, fadeOutUs = if (last) c.snd.fadeOutUs else 0L),
            )
            pieces += piece
            at += piece.durationUs
        }
        if (pieces.isEmpty()) return 0
        val removedUs = c.durationUs - pieces.sumOf { it.durationUs }
        var next = withClip(c.id) { pieces }
        if (l.trackId == V0) next = ripple(next.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips)) }, c.endUs, -removedUs)
        commit(next)
        if (soundClipId != null) soundClipId = pieces.first().id
        selectedClipId = pieces.first().id
        return cuts.size
    }

    fun deleteSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        // A clip in a group goes with all the others of its group.
        val members = groupMembers(l.clip)
        if (members.any { it.trackId in lockedTracks }) { if (members.size > 1) tell("A lane in this group is locked"); return }
        var ts = tracks.map { t -> t.copy(clips = t.clips.filter { c -> members.none { it.clip.id == c.id } }) }
        // What sat on V0 leaves a gap there; the other lanes close up after each one, the last one first.
        for (m in members.filter { it.trackId == V0 }.sortedByDescending { it.clip.startUs }) ts = ripple(ts, m.clip.endUs, -m.clip.durationUs)
        commit(ts)
        if (members.size > 1) tell("Deleted ${members.size} clips")
    }

    /**
     * Duplicate: a parallel copy at the same time, on the next lane of the same kind above this one. If that
     * lane has anything in the way (even partly), nothing there is moved: a new lane is opened directly
     * above this one for the copy instead.
     */
    /**
     * Duplicate: a parallel copy at the same time, on a new lane opened directly above this one, so nothing
     * already on the timeline is moved or covered.
     */
    fun duplicateSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        // A clip in a group is copied with all the others of its group; the copies form a group of their own.
        val members = groupMembers(l.clip)
        if (members.any { it.trackId in lockedTracks }) { if (members.size > 1) tell("A lane in this group is locked"); return }
        val newGroup = if (members.size > 1) (tracks.flatMap { it.clips }.maxOfOrNull { it.group } ?: 0L) + 1 else 0L
        val list = tracks.toMutableList()
        var selectCopy = l.clip.id
        // The highest lane first, so the places of the lanes still to do do not move.
        for (m in members.sortedByDescending { x -> tracks.indexOfFirst { t -> t.id == x.trackId } }) {
            val idx = list.indexOfFirst { it.id == m.trackId }
            val src = list[idx]
            // A transition belongs to the cut it sits on; the copy has no cut, so it starts plain.
            val copy = m.clip.copy(id = nextClipId++, transition = null, group = newGroup)
            list.add(idx + 1, Track(nextTrackId++, src.video, listOf(copy), nextName(src.video, list), src.captions))
            if (m.clip.id == l.clip.id) selectCopy = copy.id
        }
        commit(list)
        selectedClipId = selectCopy
    }

    fun undo() {
        val prev = undo.removeLastOrNull() ?: return
        redo.addLast(tracks)
        apply(prev)
        saveHistorySoon()
    }

    fun redo() {
        val next = redo.removeLastOrNull() ?: return
        undo.addLast(tracks)
        apply(next)
        saveHistorySoon()
    }

    private fun pushUndo(before: List<Track>) {
        undo.addLast(before)
        if (undo.size > 200) undo.removeFirst()
        redo.clear()
        saveHistorySoon()
    }

    // Undo history is kept with the project (its most recent steps), so it survives closing the app.
    private val saveHistoryLater = Runnable {
        val st = store ?: return@Runnable
        val u = undo.toList().takeLast(HISTORY_KEPT)
        val r = redo.toList().takeLast(HISTORY_KEPT)
        viewModelScope.launch(saver) { runCatching { st.saveHistory(u, r) } }
    }

    private fun saveHistorySoon() {
        main.removeCallbacks(saveHistoryLater)
        main.postDelayed(saveHistoryLater, 1200)
    }

    private fun commit(ts: List<Track>) {
        pushUndo(tracks)
        apply(ts)
    }

    /**
     * Rules 1, 2, 4 and 5: V0 always exists and is packed from zero, empty lanes close, no video layer
     * sits below V0, and with V0 empty the layer above it becomes V0. Lane order is otherwise kept.
     */
    private fun normalize(ts: List<Track>): List<Track> {
        var list = ts.filter { it.id == V0 || it.clips.isNotEmpty() }.map { t -> t.copy(clips = t.clips.sortedBy { it.startUs }) }
        if (list.none { it.id == V0 }) {
            val at = list.indexOfFirst { it.video }.let { if (it < 0) list.size else it }
            list = list.take(at) + Track(V0, true, emptyList()) + list.drop(at)
        }
        val base = list.indexOfFirst { it.id == V0 }
        // Only a layer of pictures takes V0's place (never a caption layer).
        val above = list.drop(base + 1).firstOrNull { it.pictures }
        if (list[base].clips.isEmpty() && above != null && above.id !in lockedTracks && V0 !in lockedTracks) {
            // The layer's eye and mute state follow it down to V0.
            fun carry(set: Set<Int>) = if (above.id in set) set - above.id + V0 else set - V0
            hiddenTracks = carry(hiddenTracks)
            mutedTracks = carry(mutedTracks)
            // Its gaps close as it becomes gapless, last gap first so earlier positions stay valid; the other lanes ripple along.
            val gaps = ArrayList<Pair<Long, Long>>()
            var cursor = 0L
            for (c in above.clips) {
                if (c.startUs > cursor) gaps += cursor to c.startUs
                cursor = c.endUs
            }
            for ((from, to) in gaps.asReversed()) list = ripple(list, to, from - to)
            list = list.filter { it.id != above.id }.map { if (it.id == V0) it.copy(clips = above.clips) else it }
        }
        val v0 = list.indexOfFirst { it.id == V0 }
        val stray = list.take(v0).filter { it.video }
        if (stray.isNotEmpty()) list = list.take(v0).filter { !it.video } + list[v0] + stray + list.drop(v0 + 1)
        // Text lanes are visual layers like any other: named V1, V2… (projects from before called them C1, C2…).
        if (list.any { it.captions && it.name.startsWith("C") }) {
            val named = ArrayList<Track>()
            for (t in list) named += if (t.captions && t.name.startsWith("C")) t.copy(name = nextName(true, list.filter { o -> !(o.captions && o.name.startsWith("C")) } + named)) else t
            list = named
        }
        return list.map { if (it.id == V0) it.copy(clips = pack(it.clips)) else it }
    }

    private fun apply(ts: List<Track>, save: Boolean = true) {
        tracks = normalize(ts)
        playheadUs = playheadUs.coerceIn(0L, totalUs)
        if (selectedClipId?.let(::locate) == null) selectedClipId = null
        val ids = tracks.map { it.id }.toSet()
        (layers.keys - ids).forEach {
            layers.remove(it)?.release()
            trackVisible.remove(it)
            layerActive.remove(it)
        }
        for (id in ids) if (id !in layers) {
            layerActive[id] = 0
            val video = tracks.first { it.id == id }.video
            layers[id] = LayerPlayer(getApplication(), audioOnly = !video, probeName = "T$id") { active -> layerActive[id] = active }
        }
        syncLayers(true)
        canUndo = undo.isNotEmpty()
        canRedo = redo.isNotEmpty()
        if (save) save()
    }

    /** False while a change is waiting to be written; the save button shows it. */
    var allSaved by mutableStateOf(true)
        private set
    /** When the project last reached storage (wall-clock millis). */
    var lastSavedAt by mutableLongStateOf(0L)
        private set
    /** Bumped when a save asked for with the save button has completed, for its confirmation. */
    var manualSaveTick by mutableIntStateOf(0)
        private set

    private fun uiState() = UiState(playheadUs, _pxPerSec, _laneScale, _snap, mutedTracks, hiddenTracks, lockedTracks, markers)

    /** Every edit is written straight away, in the background. */
    private fun save() {
        main.removeCallbacks(saveLater)
        val st = store ?: return
        val m = meta
        val a = assets.values.toList()
        val t = tracks
        val ui = uiState()
        allSaved = false
        viewModelScope.launch(saver) {
            runCatching { st.save(a, t, ui, m) }.onSuccess {
                main.post {
                    lastSavedAt = System.currentTimeMillis()
                    allSaved = true
                }
            }
        }
    }

    // Small changes that happen in bursts (zooming, scrolling the playhead) are written once they settle.
    private val saveLater = Runnable { save() }

    private fun saveSoon() {
        allSaved = false
        main.removeCallbacks(saveLater)
        main.postDelayed(saveLater, 800)
    }

    /** Writes now, on this thread: used when the app goes to the background, so nothing is lost if it is then closed. */
    fun flush() {
        main.removeCallbacks(saveLater)
        if (main.hasCallbacks(saveHistoryLater)) {
            main.removeCallbacks(saveHistoryLater)
            store?.let { st -> runCatching { st.saveHistory(undo.toList().takeLast(HISTORY_KEPT), redo.toList().takeLast(HISTORY_KEPT)) } }
        }
        val st = store ?: return
        runCatching { st.save(assets.values.toList(), tracks, uiState(), meta) }.onSuccess {
            lastSavedAt = System.currentTimeMillis()
            allSaved = true
        }
    }

    /** The save button: writes at once and confirms it. */
    fun saveManually() {
        flush()
        manualSaveTick++
    }

    val clipCount: Int get() = tracks.sumOf { it.clips.size }

    /** Whether any clip on lane [trackId] has sound (a visual lane then offers a mute). */
    fun laneHasSound(trackId: Int): Boolean = tracks.firstOrNull { it.id == trackId }?.clips?.any { c -> assets[c.assetId]?.let { it.hasAudio && !it.isImage } == true } == true

    fun toggleMute(trackId: Int) {
        mutedTracks = if (trackId in mutedTracks) mutedTracks - trackId else mutedTracks + trackId
        syncLayers(false)
        saveSoon()
    }

    fun toggleHidden(trackId: Int) {
        hiddenTracks = if (trackId in hiddenTracks) hiddenTracks - trackId else hiddenTracks + trackId
        saveSoon()
    }

    fun toggleLock(trackId: Int) {
        lockedTracks = if (trackId in lockedTracks) lockedTracks - trackId else lockedTracks + trackId
        saveSoon()
        if (selectedClipId?.let(::locate)?.trackId == trackId) selectedClipId = null
    }

    // ---- transport -----------------------------------------------------------------

    /**
     * What playback reads for [a]. Video always plays from a proxy, never the original: the edit proxy, or until
     * that is made the quick scrub proxy (picture only). With neither yet, there is nothing to play (null) and the
     * clip waits: the original is never played, since proxies are always made in the end. Sound files and pictures
     * are light and play as they are.
     */
    private fun sourceOf(a: MediaAsset): String? {
        if (a.isAudio || a.isImage) return originalOf(a)
        // Proxy turned off: the original plays, however heavy. A fast phone (or a light clip) keeps up; a slow one drops
        // frames, but the picture is always the real one.
        if (nativePlayback) return originalOf(a)
        playProxies[a.id]?.let { return Uri.fromFile(File(it)).toString() }
        proxies[a.id]?.let { return Uri.fromFile(File(it)).toString() }
        return null
    }

    /**
     * Play the original files instead of the edit proxies (remembered on this phone). Off by default: proxies keep
     * any phone smooth. On, playback is the real picture in real time, dropping frames where the phone can't keep up.
     * Scrubbing still uses the light scrub proxy, and export always reads the originals either way.
     */
    var nativePlayback by mutableStateOf(getApplication<Application>().getSharedPreferences("playback", 0).getBoolean("native", false))
        private set

    fun chooseNativePlayback(on: Boolean) {
        if (on == nativePlayback) return
        nativePlayback = on
        getApplication<Application>().getSharedPreferences("playback", 0).edit().putBoolean("native", on).apply()
        itemStamp = null // every lane's item names its source: build them again and reload the players
        syncLayers(true)
    }

    /** The picture alone, filling the screen (opened from the corner of the preview). */
    var fullscreen by mutableStateOf(false)

    /** What the preview's pictures come from right now, for the small indicator beside the timecode. */
    enum class Source { SCRUB, EDIT, NATIVE, OPTIMIZING }

    val previewSource: Pair<Source, String>
        get() {
            optimizingHere?.let { (_, pct) -> return Source.OPTIMIZING to ("Optimizing" + (pct?.let { " $it%" } ?: "")) }
            if (scrubbing && showProxy) return Source.SCRUB to "Scrub proxy"
            if (nativePlayback && !scrubbing) return Source.NATIVE to (if (isPlaying) "Native · live" else "Native")
            if (isPlaying || scrubbing) return Source.EDIT to "Edit proxy"
            // At rest: how many of the video pictures on screen are already the originals' own frames.
            var visible = 0
            for (t in tracks) {
                if (!t.pictures || t.id in hiddenTracks) continue
                val c = t.clipAt(playheadUs) ?: continue
                val a = assets[c.assetId] ?: continue
                if (a.isImage || a.isAudio) continue
                visible++
            }
            val native = restReady.size
            return when {
                visible == 0 -> Source.NATIVE to "Native"
                native >= visible -> Source.NATIVE to "Native"
                native > 0 -> Source.NATIVE to "Native $native/$visible"
                else -> Source.EDIT to "Edit proxy"
            }
        }

    /** The clip on screen at the playhead is still waiting for its edit proxy: (asset name, percent or null). */
    val optimizingHere: Pair<String, Int?>?
        get() {
            if (nativePlayback) return null // the original plays: nothing to wait for
            for (t in tracks) if (t.pictures && t.id !in hiddenTracks) {
                val c = t.clipAt(playheadUs) ?: continue
                val a = assets[c.assetId] ?: continue
                if (a.isAudio || a.isImage || a.id in playProxies) continue
                return a.name to (if (jobAssetId == a.id && jobKind == ProxyBuilder.Kind.PLAY) jobPercent else null)
            }
            return null
        }

    /** Files that cannot be seeked get a seekable copy, made once without re-encoding; the original otherwise. */
    var seekables by mutableStateOf<Map<Int, String>>(emptyMap())
        private set

    fun originalOf(a: MediaAsset): String = seekables[a.id]?.let { Uri.fromFile(File(it)).toString() } ?: a.uri

    /**
     * What a lane's player loads for [c]. Clips either side of a transition are lengthened into their source
     * by half the transition, so both keep moving through the blend: the clip leaving runs on past the cut,
     * and the one arriving starts before it. Where the source has nothing more, it holds on its last frame.
     * The same lengthened item is used throughout, so the player never has to reload when a blend starts.
     */
    private fun item(c: Clip?, lane: Track? = null): LayerPlayer.Item? {
        if (c == null) return null
        // Made once per clip and kept until the timeline or a proxy changes: playback asks for it every frame.
        val stamp = itemStamp
        if (stamp == null || stamp.first !== tracks || stamp.second !== playProxies || stamp.third !== proxies) {
            itemCache.clear()
            itemStamp = Triple(tracks, playProxies, proxies)
        }
        val cacheKey = if (lane == null) c else Pair(lane.id, c)
        if (itemCache.containsKey(cacheKey)) return itemCache[cacheKey]
        return buildItem(c, lane).also { itemCache[cacheKey] = it }
    }

    private val itemCache = HashMap<Any, LayerPlayer.Item?>()
    private var itemStamp: Triple<List<Track>, Map<Int, String>, Map<Int, String>>? = null

    private fun buildItem(c: Clip?, lane: Track? = null): LayerPlayer.Item? {
        val a = c?.let { assets[it.assetId] } ?: return null
        var clip: Clip = c
        if (lane != null && lane.pictures) {
            val after = lane.clips.firstOrNull { it.startUs == c.endUs && it.transition != null }
            val tIn = c.transition?.takeIf { lane.clips.any { it.endUs == c.startUs } }
            val longest = if (a.isImage) Long.MAX_VALUE / 4 else a.durationUs
            if (after != null) clip = clip.copy(outUs = minOf(longest, clip.outUs + (after.transition!!.durationUs / 2 * clip.speed).toLong()))
            if (tIn != null) {
                // Half the transition before the cut, in source time at this clip's speed (pictures always have it).
                val want = (tIn.durationUs / 2 * clip.speed).toLong()
                val pre = if (a.isImage) want else minOf(want, clip.inUs)
                clip = clip.copy(inUs = clip.inUs - pre, startUs = clip.startUs - (pre / clip.speed).toLong())
            }
        }
        val source = sourceOf(a) ?: return null
        return LayerPlayer.Item(clip, source, clip.outUs >= a.durationUs, if (a.isImage) a.mime else null)
    }

    private fun playClips(t: Track): List<Clip> {
        joined[t.id]?.let { if (it.first === t.clips) return it.second }
        val out = ArrayList<Clip>(t.clips.size)
        // In time order, so the clip at any moment can be found by halving (see [laneAt]).
        for (c in t.clips.sortedBy { it.startUs }) {
            val last = out.lastOrNull()
            // Joined only when the sound carries straight on too: same settings and no fade at the join.
            val sameSound = c.snd == last?.snd && c.snd.fadeInUs == 0L && c.snd.fadeOutUs == 0L && c.speed == last.speed
            if (last != null && sameSound && c.transition == null && last.assetId == c.assetId && last.outUs == c.inUs && last.endUs == c.startUs) out[out.size - 1] = last.copy(outUs = c.outUs)
            else out += c
        }
        joined[t.id] = t.clips to out
        return out
    }

    /** Index of the first clip in [clips] (in time order) that ends after [us]: the one under it, or the next one. */
    private fun laneAt(clips: List<Clip>, us: Long): Int {
        var lo = 0
        var hi = clips.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (clips[mid].endUs <= us) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** What clip [c] sounds like at the playhead: volume, fades, mute and normalising, with its pan and equaliser. */
    private fun soundOf(c: Clip): SoundNow {
        val sn = c.snd
        // The Sound page on "current sound": only the clip being worked on is heard (a joined run of the same file
        // that contains it counts as it). On "global sound" everything plays, as it will in the export.
        soundClipId?.takeIf { !soundHearAll || hearingClip }?.let { id ->
            val s = soundSolo
            val its = c.id == id || (s != null && c.assetId == s.assetId && c.startUs <= s.startUs && c.endUs >= s.endUs)
            if (!its) return SoundNow(0f, sn.pan, sn.bass, sn.mid, sn.treble, sn.fx)
        }
        var env = 1f
        if (sn.fadeInUs > 0) env *= ((playheadUs - c.startUs).toFloat() / sn.fadeInUs).coerceIn(0f, 1f)
        if (sn.fadeOutUs > 0) env *= ((c.endUs - playheadUs).toFloat() / sn.fadeOutUs).coerceIn(0f, 1f)
        val gain = if (sn.muted) 0f else sn.volume * env * (if (sn.normalize) normalizeGain(c) else 1f)
        return SoundNow(gain * duckGain(c, playheadUs), sn.pan, sn.bass, sn.mid, sn.treble, sn.fx)
    }

    // ---- auto-duck ------------------------------------------------------------------------------------------------

    private var duckStamp: Int? = null
    private val duckCurves = HashMap<Long, FloatArray>()

    /** Steps per second of a duck curve (the waveform's own rate). */
    private val duckRate = WaveformCache.PEAKS_PER_SEC

    /** Clip [c]'s auto-duck gain at timeline time [us] (1 when it does not duck), as the preview and the export use it. */
    fun duckGain(c: Clip, us: Long): Float {
        if (!c.snd.fx.duckOn) return 1f
        val curve = duckCurve(c)
        if (curve.isEmpty()) return 1f
        val pos = (us - c.startUs).toDouble() * duckRate / 1e6
        val i = pos.toInt().coerceIn(0, curve.size - 1)
        val j = (i + 1).coerceAtMost(curve.size - 1)
        val f = (pos - i).toFloat().coerceIn(0f, 1f)
        return curve[i] + (curve[j] - curve[i]) * f
    }

    /**
     * Clip [c]'s duck curve over its time on the timeline, [duckRate] steps a second: the other clips' sound (from their
     * waveforms, at their own levels, any lane not muted, other ducking clips not counted) looked at a little ahead, so
     * the clip is already down when the voice starts; gliding down and back up over the fade time.
     */
    fun duckCurve(c: Clip): FloatArray {
        // Rebuilt only when something it depends on changes (where clips are and how loud, their sound files, mutes);
        // dragging an equaliser or effect slider does not touch it.
        var stamp = mutedTracks.hashCode() * 31 + waves.version
        for (t in tracks) for (o in t.clips) {
            stamp = stamp * 31 + o.id.hashCode(); stamp = stamp * 31 + o.startUs.hashCode(); stamp = stamp * 31 + o.inUs.hashCode()
            stamp = stamp * 31 + o.outUs.hashCode(); stamp = stamp * 31 + o.speed.hashCode(); stamp = stamp * 31 + o.snd.volume.hashCode()
            stamp = stamp * 31 + o.snd.muted.hashCode(); stamp = stamp * 31 + o.snd.fx.duckOn.hashCode()
            if (o.snd.fx.duckOn) { stamp = stamp * 31 + o.snd.fx.duckDb.hashCode(); stamp = stamp * 31 + o.snd.fx.duckThreshold.hashCode(); stamp = stamp * 31 + o.snd.fx.duckFadeMs.hashCode() }
        }
        if (duckStamp != stamp) { duckStamp = stamp; duckCurves.clear() }
        duckCurves[c.id]?.let { return it }
        val fx = c.snd.fx
        val steps = (c.durationUs * duckRate / 1_000_000L).toInt() + 2
        val others = tracks.filter { it.id !in mutedTracks && !it.captions }.flatMap { it.clips }.filter { o ->
            o.id != c.id && !o.snd.muted && !o.snd.fx.duckOn && o.endUs > c.startUs && o.startUs < c.endUs &&
                assets[o.assetId]?.let { it.hasAudio || it.isAudio } == true
        }
        val threshold = 10f.pow(fx.duckThreshold / 20f)
        val down = 10f.pow(fx.duckDb / 20f)
        val look = (fx.duckFadeMs / 2 / 1000f * duckRate).toInt()
        val present = BooleanArray(steps)
        for (o in others) {
            val a = assets[o.assetId] ?: continue
            val peaks = waves.get(a)
            if (peaks == null) { waves.request(a); continue }
            for (k in 0 until steps) {
                if (present[k]) continue
                val us = c.startUs + k * 1_000_000L / duckRate
                if (us < o.startUs || us >= o.endUs) continue
                val src = o.inUs + ((us - o.startUs) * o.speed).toLong()
                val i = (src * duckRate / 1_000_000L).toInt().coerceIn(0, peaks.size - 1)
                val lev = (peaks[i].toInt() and 0xFF) / 255f * o.snd.volume
                if (lev > threshold) present[k] = true
            }
        }
        // Held open across short gaps between words (300 ms), then looked ahead and smoothed.
        val hold = (0.3f * duckRate).toInt()
        val held = BooleanArray(steps)
        var last = -10_000
        for (k in 0 until steps) { if (present[k]) last = k; held[k] = k - last <= hold }
        val out = FloatArray(steps)
        val stepMs = 1000f / duckRate
        val a = (stepMs / fx.duckFadeMs.coerceAtLeast(stepMs)).coerceIn(0f, 1f)
        var g = 1f
        for (k in 0 until steps) {
            val ahead = held[(k + look).coerceAtMost(steps - 1)] || held[k]
            val target = if (ahead) down else 1f
            g += (target - g) * a
            out[k] = g
        }
        duckCurves[c.id] = out
        return out
    }

    private val normCache = HashMap<String, Float>()

    /** The gain that brings [c]'s loudest moment to −1 dB, from its waveform (up to +18 dB, down to −20 dB). */
    fun normalizeGain(c: Clip): Float {
        val a = assets[c.assetId] ?: return 1f
        val key = "${a.uri}|${c.inUs}|${c.outUs}"
        normCache[key]?.let { return it }
        val peaks = waves.get(a) ?: return 1f
        val i0 = (c.inUs * WaveformCache.PEAKS_PER_SEC / 1_000_000L).toInt().coerceIn(0, peaks.size)
        val i1 = (c.outUs * WaveformCache.PEAKS_PER_SEC / 1_000_000L).toInt().coerceIn(i0, peaks.size)
        var m = 0
        for (i in i0 until i1) m = maxOf(m, peaks[i].toInt() and 0xFF)
        val g = (0.89f / (m / 255f).coerceAtLeast(0.02f)).coerceIn(0.1f, 8f)
        return g.also { normCache[key] = it }
    }

    /** Points every lane at the playhead: the clip under it, and the next one if it is close. */
    /** [only]: just that lane (a scrub spreads the lanes over successive frames); null for all of them. */
    private fun syncLayers(exact: Boolean, light: Boolean = false, only: Int? = null) {
        // While playback is starting, every lane is held at the playhead until all are ready, then all start together.
        val playing = isPlaying && !scrubbing && clockRunning
        // While paused, a clip up to ten seconds away is kept parked so that pressing play does not have to open a decoder.
        // While proxies are being made, nothing is parked ahead when paused: those codecs are the proxy job's.
        // Playing, a clip is parked only once it is close (its player then has well over a second to get ready): with many
        // lanes, parking further ahead would hold a decoder per lane for nothing and run the phone out of them.
        // Paused, nothing is parked ahead either: eight layers with a spare player each would hold more decoders than the
        // phone has, and the ones the system then takes back show garbled or black pictures. Play starts all lanes
        // together anyway, so a parked clip gains nothing at rest.
        val reach = if (playing) 1_500_000L else 0L
        for (t in tracks) {
            if (only != null && t.id != only) continue
            val lp = layers[t.id] ?: continue
            lp.rate = playRate
            lp.setVolume(if (t.id in mutedTracks) 0f else 1f)
            val clips = playClips(t)
            // Found by halving the lane's clips (they are in time order), not by walking through all of them.
            val at = laneAt(clips, playheadUs)
            val current = clips.getOrNull(at)?.takeIf { playheadUs >= it.startUs }
            val next = clips.getOrNull(if (current != null) at + 1 else at)?.takeIf { it.startUs > playheadUs && it.startUs - playheadUs < reach }
            // In the second half of a transition the clip being left keeps playing underneath the one arriving.
            val tr = current?.transition?.takeIf { t.video }
            val fadeOut = tr?.crossfade != false
            val leaving = if (tr != null && playheadUs < current.startUs + tr.durationUs / 2) clips.getOrNull(at - 1)?.takeIf { it.endUs == current.startUs } else null
            // In the first half, the arriving clip is already rolling (it is "next" and starts early), so both are heard.
            val coming = next?.transition?.takeIf { t.video && next.startUs - playheadUs < it.durationUs / 2 && current?.endUs == next.startUs }
            // With the crossfade turned off, the sound cuts at the edit while the picture still blends.
            val fade = if (leaving != null) fadeOut else coming?.crossfade != false
            lp.sync(item(current, t), item(next, t), playheadUs, playing, exact, item(leaving, t), light)
            // How much of the crossfade the clip under the playhead has (the other player gets the rest).
            val mix = when {
                !fade -> null
                tr != null && leaving != null -> 0.5f + (playheadUs - current.startUs).toFloat() / tr.durationUs
                coming != null -> 0.5f - (next.startUs - playheadUs).toFloat() / coming.durationUs
                else -> null
            }?.let { if (coming != null && leaving == null) 1f - it else it }?.coerceIn(0f, 1f)
            val other = leaving ?: next?.takeIf { coming != null }
            val cur = current?.let { soundOf(it) }
            val oth = if (mix == null) null else other?.let { soundOf(it) }
            lp.setSound(
                cur?.let { it.copy(gain = it.gain * (mix ?: 1f)) }, current?.snd?.pitch ?: 0f,
                oth?.let { it.copy(gain = it.gain * (1f - (mix ?: 1f))) }, other?.snd?.pitch ?: 0f,
            )
            val visible = t.pictures && current != null
            if (trackVisible[t.id] != visible) trackVisible[t.id] = visible
        }
        if (only == null) updateStill()
        scheduleRest(!playing && !scrubbing && trimOrig == null && moveOrig == null && !proxyBusy)
    }

    /** Brings the full-resolution still to the playhead when at rest, and takes it away otherwise. */
    // ---- native frames at rest ---------------------------------------------------------


    /** Called on every change while at rest: once the playhead has settled, the originals' frames are fetched. */
    private fun scheduleRest(atRest: Boolean) {
        val key = if (atRest) "$playheadUs|${System.identityHashCode(tracks)}|${hiddenTracks}" else null
        if (key == restKey) return
        restKey = key
        restGen++
        restTries = 0
        restQueued.clear()
        // Anything moving: the decoders go to playback; thumbnails and exact frames wait.
        thumbs.paused = key == null
        if (key == null) {
            restExec.execute { grabbers[0].close() }
            restExec2.execute { grabbers[1].close() }
        }
        if (restReady.isNotEmpty()) restReady = emptyMap()
        main.removeCallbacks(restLater)
        if (key != null) main.postDelayed(restLater, 200)
    }

    private class RestJob(val trackId: Int, val key: String, val source: String, val srcUs: Long, val w: Int, val h: Int)

    /**
     * Fetches, for every picture lane showing a clip at the playhead, the exact frame from the original file, at the size
     * it is shown at, largest first, one at a time. Each lane switches from the proxy to it as it arrives.
     */
    private fun refineRest() {
        if (isPlaying || scrubbing || proxyBusy || trimOrig != null || moveOrig != null) return
        val gen = restGen
        val screenW = getApplication<Application>().resources.displayMetrics.widthPixels.toFloat()
        val canvasW = screenW
        val canvasH = screenW / meta.aspect.coerceAtLeast(0.1f)
        val jobs = ArrayList<Pair<Float, RestJob>>()
        var unsure = false
        for (t in tracks) {
            if (!t.pictures || t.id in hiddenTracks) continue
            if (restReady.containsKey(t.id) || t.id in restQueued) continue
            val c = t.clipAt(playheadUs) ?: continue
            if (laneFx(t) != null) continue
            val a = assets[c.assetId] ?: continue
            if (a.isImage || a.isAudio || a.width <= 0) continue
            val (bw, bh) = CanvasGeoMath.base(canvasW, canvasH, a.width.toFloat() / a.height, meta.scaling == "Fill")
            val scale = (centreScaleOf(c) * c.tf.scale).coerceAtLeast(0.05f)
            // Decoded at the size it is shown at, but never less than 270 pixels on its short side (small windows stay
            // crisp) and never more than the file has; in exactly the file's shape, so it fits the frame it replaces.
            val shownW = bw * scale
            val shortSide = minOf(a.width, a.height).toFloat()
            val want = maxOf(shownW / a.width * shortSide, 270f).coerceAtMost(shortSide)
            val w = (a.width * want / shortSide).roundToInt().coerceAtLeast(2)
            val h = (a.height * want / shortSide).roundToInt().coerceAtLeast(2)
            // The very frame the lane has on screen (players report it), so the swap shows the same picture, sharper;
            // the playhead's own time only if the player has not reported one.
            val srcUs = c.srcAt(playheadUs - c.startUs)
            val clips = playClips(t)
            val pc = clips.getOrNull(laneAt(clips, playheadUs))
            // The very frame on screen; if it cannot be told yet, this lane waits for the next pass rather than guess.
            val shown = pc?.let { item(it, t) }?.let { onScreenFrameUs(t, it) }?.takeIf { abs(it - srcUs) < 500_000L }
            if (shown == null) {
                unsure = true
                continue
            }
            val frameUs = shown
            restQueued += t.id
            jobs += (bw * bh * scale * scale) to RestJob(t.id, "${c.id}@$frameUs", originalOf(a), frameUs, w, h)
        }
        jobs.sortByDescending { it.first }
        if (unsure && restTries < 6) {
            restTries++
            main.postDelayed(restLater, 250)
        }
        val app = getApplication<Application>()
        val t0 = android.os.SystemClock.uptimeMillis()
        // Largest first, shared between the two workers in turn.
        for (w in 0 until REST_WORKERS) {
            val mine = jobs.filterIndexed { i, _ -> i % REST_WORKERS == w }.map { it.second }
            (if (w == 0) restExec else restExec2).execute {
                for ((n, j) in mine.withIndex()) {
                    if (gen != restGen) { grabbers[w].close(); return@execute }
                    // The exact frame, decoded by the file's own decoder (see ExactFrameGrabber: the platform's retriever
                    // hands back the keyframe before it instead, seconds away in long-keyframe footage).
                    val bmp = grabbers[w].grab(j.source, j.srcUs, j.w, j.h) { gen != restGen } ?: continue
                    main.post {
                        if (gen != restGen) return@post
                        // The lane switches to it only once it has been drawn, never showing a stale or empty picture first.
                        GradeGl.view("R${j.trackId}")?.showStill(bmp) {
                            if (gen != restGen) return@showStill
                            restReady = restReady + (j.trackId to j.key)
                            android.util.Log.d("PlayProbe", "REST lane ${j.trackId} native ${bmp.width}x${bmp.height} after ${android.os.SystemClock.uptimeMillis() - t0}ms")
                        }
                    }
                }
                // Done: the decoder goes back to the phone, for playback.
                grabbers[w].close()
            }
        }
    }

    /** A proxy is being made; the editor keeps its own codec use to a minimum meanwhile. */
    private val proxyBusy: Boolean get() = jobAssetId != -1

    private fun updateStill() {
        // The full-quality still is a decoder of the original (often 4K): not while a proxy job needs the hardware.
        // The single full-screen still is replaced by native frames for every lane (see refineRest); it stays off.
        val top: Located? = null
        val a = top?.let { assets[it.clip.assetId] }
        // Nothing to improve on if the lane is already showing the original; and a transition or animation
        // in progress is drawn by the lanes themselves, which a still on top would hide.
        // Only when that one picture fills the canvas as it is: the still covers the whole canvas, so with a
        // placed or cropped layer, or with more than one layer showing, it would hide what is underneath.
        val layersShowing = tracks.count { it.pictures && it.id !in hiddenTracks && it.clipAt(playheadUs) != null }
        if (top == null || a == null || a.isImage || nativePlayback || a.id !in playProxies || tracks.any { it.pictures && laneFx(it) != null } ||
            !top.clip.tf.isIdentity || layersShowing > 1
        ) {
            stillWanted = false
            stillVisible = false
            return
        }
        stillWanted = true
        val ms = top.clip.srcAt(playheadUs - top.startUs) / 1000L
        val src = originalOf(a)
        if (stillLoaded != src || abs(still.currentPosition - ms) > 4L) stillAskedAt = System.nanoTime()
        if (stillLoaded != src) {
            stillLoaded = src
            stillSource = a.uri
            stillVisible = false
            still.setMediaItem(MediaItem.fromUri(src), ms)
            still.prepare()
        } else if (abs(still.currentPosition - ms) > 4L) {
            stillVisible = false
            still.seekTo(ms)
        }
    }

    /** Timeline time according to the first lane that is actually playing a clip. */
    private fun leadClock(): Long? {
        for (t in tracks) {
            val c = playClips(t).firstOrNull { playheadUs >= it.startUs && playheadUs < it.endUs } ?: continue
            val i = item(c, t) ?: continue
            layers[t.id]?.clockOf(i)?.let { return it }
        }
        return null
    }

    fun togglePlay() {
        if (isPlaying) {
            pause()
            return
        }
        if (totalUs <= 0L) return
        if (playheadUs >= totalUs - 50_000L) playheadUs = 0L
        isPlaying = true
        clockRunning = false
        lastFrameNanos = 0L
        // Give the players a moment to actually start before time moves, so nothing begins late.
        startHoldUntil = System.nanoTime() + 1_000_000_000L
        syncLayers(true)
    }

    fun pause() {
        // Stop on the frame that is on screen, not on the clock (which runs a little ahead of the pictures): the playhead
        // moves to the very frame the top picture is showing, so nothing jumps and the native frame is that same frame.
        if (isPlaying) shownFrameTime()?.let { playheadUs = it.coerceIn(0L, totalUs) }
        isPlaying = false
        stopAtUs = Long.MAX_VALUE
        hearingClip = false
        saveSoon()
        layers.values.forEach { it.pause() }
        updateStill()
        scheduleRest(!scrubbing && trimOrig == null && moveOrig == null && !proxyBusy)
    }

    /**
     * Called once per display frame while playing. The clock is a lane that is really playing, so
     * sound and picture set the pace and that lane never needs correcting; in gaps, time just runs.
     */
    fun onFrame(nanos: Long) {
        val dtUs = if (lastFrameNanos == 0L) 0L else (nanos - lastFrameNanos) / 1000L
        lastFrameNanos = nanos
        if (isPlaying && dtUs > 30_000L) android.util.Log.d("PlayProbe", "UI FRAME GAP ${dtUs / 1000}ms")
        if (!isPlaying || scrubbing || trimOrig != null || moveOrig != null) return
        val somethingHere = tracks.any { it.clipAt(playheadUs) != null }
        playheadUs = if (!clockRunning) {
            // Starting: every lane is held, paused, at the playhead until all of them are ready (or a second has passed);
            // then the clock starts and they all start on the same frame, so none runs ahead and has to wait.
            if (allReady() || !somethingHere || nanos >= startHoldUntil) clockRunning = true
            playheadUs
        } else {
            // Running: the timeline keeps its own steady time, from the display's frame clock. Every lane follows
            // it; a lane that slips is brought back on its own and can never hold up the playhead or the others.
            playheadUs + (dtUs.coerceAtMost(250_000L) * playRate).toLong()
        }.coerceAtMost(totalUs)
        if (playheadUs >= totalUs || playheadUs >= stopAtUs) {
            pause()
            return
        }
        val t0 = System.nanoTime()
        syncLayers(false)
        val ms = (System.nanoTime() - t0) / 1e6
        if (ms > 2.0) android.util.Log.d("PlayProbe", "SLOW sync %.1fms".format(ms))
    }

    private fun allReady(): Boolean = tracks.all { t ->
        val clips = playClips(t)
        val c = clips.getOrNull(laneAt(clips, playheadUs))?.takeIf { playheadUs >= it.startUs } ?: return@all true
        val i = item(c, t) ?: return@all true
        layers[t.id]?.ready(i) != false
    }

    /**
     * The file time of the frame lane [t] really has on screen for [item]: the view's stamp on the frame it drew, matched to
     * the player's record of what it released with that stamp. Exact; null if it cannot be told.
     */
    private fun onScreenFrameUs(t: Track, item: LayerPlayer.Item): Long? {
        val lp = layers[t.id] ?: return null
        if (lp.shownFrameUs(item) == null) return null
        val k = lp.activeIndex
        val ns = GradeGl.view("L${t.id}-$k")?.lastFrameNs?.takeIf { it != 0L } ?: return null
        return lp.frameForStamp(k, ns)
    }

    /** Timeline time of the frame the top picture lane really has on screen, if it is close to the playhead. */
    private fun shownFrameTime(): Long? {
        for (t in tracks.asReversed()) {
            if (!t.pictures || t.id in hiddenTracks) continue
            val clips = playClips(t)
            val c = clips.getOrNull(laneAt(clips, playheadUs))?.takeIf { playheadUs >= it.startUs } ?: continue
            val i = item(c, t) ?: continue
            val pts = onScreenFrameUs(t, i) ?: return null
            val us = i.clip.startUs + ((pts - i.clip.inUs) / i.clip.speed).toLong()
            return us.takeIf { abs(it - playheadUs) < 300_000L }
        }
        return null
    }

    /** False while playback is starting and time waits for the lanes to roll. */
    private var clockRunning = false

    fun seek(us: Long) {
        pause()
        playheadUs = us.coerceIn(0L, totalUs)
        syncLayers(true)
    }

    fun stepFrames(n: Int) {
        val frameUs = 1_000_000.0 / fps
        seek((((playheadUs / frameUs).roundToLong() + n) * frameUs).roundToLong())
    }

    fun jumpClip(direction: Int) {
        val edges = (listOf(0L) + tracks.flatMap { t -> t.clips.flatMap { listOf(it.startUs, it.endUs) } }).sorted()
        val target = if (direction < 0) edges.lastOrNull { it < playheadUs - 1000L } ?: 0L
        else edges.firstOrNull { it > playheadUs + 1000L } ?: totalUs
        seek(target)
    }

    private var lastScrubSync = 0L
    private var scrubLane = 0

    /** Where the finger has taken the playhead, before the magnet pulls it onto a cut (see [scrubBy]). */
    private var scrubRaw = 0L

    fun scrubStart() {
        if (scrubbing) return
        pause()
        scrubRaw = playheadUs
        scrubbing = true
        updateStill()
    }

    /**
     * Moves the playhead by [deltaUs]. With [snap] (the finger dragging the timeline), the magnet pulls it onto a cut
     * nearby: the finger's own position is kept apart ([scrubRaw]), so the playhead lets go again as the finger moves
     * on, and the two never drift apart.
     */
    /**
     * A keyframe of the selected clip close to [us]: a light catch (a little wider than the magnet's, and on even with
     * the magnet off) so the playhead can be stopped right on one, with a tick, to change or take it away.
     */
    private fun nearKeyframe(us: Long): Long? {
        val c = motionClip() ?: return null
        if (c.keys.isEmpty() || pxPerSec <= 0f) return null
        val start = locate(c.id)?.startUs ?: return null
        val reach = (snapPx * 1.6f / pxPerSec * 1e6f).toLong()
        return c.keys.map { start + c.localOf(it) }.filter { it in start until start + c.durationUs }.minByOrNull { abs(it - us) }?.takeIf { abs(it - us) <= reach }
    }

    fun scrubBy(deltaUs: Long, snap: Boolean = false): Boolean {
        val t0 = System.nanoTime()
        val raw = ((if (snap) scrubRaw else playheadUs) + deltaUs).coerceIn(0L, totalUs)
        scrubRaw = raw
        val edge = if (snap) (nearEdge(raw, null, withPlayhead = false)?.let { if (it == 0L || it > totalUs) null else it } ?: nearKeyframe(raw)) else null
        if (snap) guide(edge)
        val target = edge ?: raw
        val moved = target != playheadUs
        playheadUs = target
        var fallback = false
        if (moved) {
            if (!showScrubFrame(target)) {
                fallback = true
                proxyActive = false
                showProxy = false
            }
            // Every layer follows the drag, not just the one the quick scrub frame stands in for: one lane per step, in
            // turn, so no single frame carries the work of all of them. The exact frame comes when the finger lets go.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastScrubSync >= 12L) {
                lastScrubSync = now
                val video = tracks.filter { it.pictures }
                if (video.isNotEmpty()) {
                    scrubLane = (scrubLane + 1) % video.size
                    syncLayers(true, light = true, only = video[scrubLane].id)
                }
            }
        }
        val ms = (System.nanoTime() - t0) / 1e6
        if (ms > 2.0) android.util.Log.d("PlayProbe", "SLOW scrub %s %.2fms".format(if (fallback) "players" else "frame", ms))
        return moved
    }

    /** Shows the proxy frame of the picture on top at [us]; false in a gap or if that clip has no proxy yet. */
    /** Where the scrub frame's picture sits: the same place as the clip it stands in for. */
    var scrubTf by mutableStateOf(Tf())
        private set

    private fun showScrubFrame(us: Long): Boolean {
        // In a transition the lanes draw the blend themselves; a single scrub frame would hide it.
        if (tracks.any { it.pictures && laneFxAt(it, us) }) return false
        // Only where one picture fills the frame alone. With layers on top of each other, the lanes draw themselves:
        // a single scrub frame for the top one, swapping between layers at their cuts, made the layer below jump (it
        // was the scrub frame one moment and that lane's own player the next) and the top one zoom in and out.
        val showing = tracks.count { it.pictures && it.id !in hiddenTracks && it.clipAt(us) != null }
        if (showing > 1) return false
        val top = topVideoAt(us) ?: return false
        val p = proxies[top.clip.assetId] ?: return false
        val aspect = assets[top.clip.assetId]?.let { it.width.toFloat() / it.height } ?: overlayAspect
        proxyActive = true
        val local = (us - top.startUs).coerceIn(0L, top.clip.durationUs - 1)
        // Placed where its keyframes have it at this moment, exactly as the lane (and the export) draws it.
        scrubShow(p, top.clip.srcAt(local), aspect, top.clip.tfAt(local), top.clip)
        return true
    }

    fun scrubEnd() {
        guide(null)
        if (!scrubbing) return
        scrubbing = false
        settle()
    }

    /** Scrolls the timeline during a drag (edge auto-scroll). The preview catches up in [settle]. */
    fun panBy(deltaUs: Long): Boolean {
        val target = (playheadUs + deltaUs).coerceIn(0L, totalUs)
        if (target == playheadUs) return false
        if (isPlaying) pause()
        playheadUs = target
        return true
    }

    /** Brings the full-quality players to the playhead and lets go of the scrub frame once they have had time to show theirs. */
    fun settle() {
        saveSoon()
        proxyActive = false
        syncLayers(true)
        main.postDelayed({ if (!scrubbing && trimOrig == null) showProxy = false }, 350)
    }

    fun zoomBy(factor: Float, min: Float, max: Float) {
        pxPerSec = (pxPerSec * factor).coerceIn(min, max)
    }

    /** The Trim tool: selects the clip under the playhead (the picture on top, else any lane) so its handles appear. */
    fun selectAtPlayhead() {
        val l = topVideoAt(playheadUs) ?: tracks.firstNotNullOfOrNull { t -> t.clipAt(playheadUs)?.let { Located(t.id, it, it.startUs) } } ?: return
        if (l.trackId !in lockedTracks) selectedClipId = l.clip.id
    }

    /** The timeline's width in pixels, as laid out. */
    var timelineW = 0f

    /** 1 as the selected clip's edges are pointed out, fading to 0. */
    var edgeFlash by mutableFloatStateOf(0f)
        private set
    private var edgeAnim: android.animation.ValueAnimator? = null

    /**
     * Trim on a picture: it has no in and out points of its own, its length is simply where its edges are. So the
     * timeline glides until the whole clip is in view with both edges in reach, and they light up to be dragged.
     */
    fun showEdges() {
        if (selectedClipId == null) selectAtPlayhead()
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) { say("This layer is locked"); return }
        pause()
        actionClipId = null
        cutMarksHidden = false
        val pps0 = pxPerSec
        val from = playheadUs
        val to = l.startUs + l.clip.durationUs / 2
        // Half the timeline for the clip, unless it already sits comfortably in view.
        val w = l.clip.durationUs / 1e6f * pps0
        val pps1 = if (timelineW > 0f && (w > timelineW * 0.6f || w < timelineW * 0.12f)) (timelineW * 0.5f / (l.clip.durationUs / 1e6f)).coerceIn(minPps, maxPps) else pps0
        edgeAnim?.cancel()
        edgeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500
            addUpdateListener { a ->
                val t = (a.currentPlayTime / 340f).coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) * (1f - it) }
                if (a.currentPlayTime < 400L) {
                    pxPerSec = pps0 * Math.pow((pps1 / pps0).toDouble(), t.toDouble()).toFloat()
                    playheadUs = (from + (to - from) * t).toLong()
                }
                edgeFlash = 1f - a.animatedFraction
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var landed = false
                override fun onAnimationEnd(a: android.animation.Animator) { edgeFlash = 0f; if (!landed) { landed = true; syncLayers(true) } }
            })
            start()
        }
        main.postDelayed({ if (!isPlaying && !scrubbing) syncLayers(true) }, 420L)
    }

    /** How far the timeline zooms out and in (pixels per second), as it was laid out. */
    var minPps = 0.1f
    var maxPps = 2000f

    /** The clip whose action bar is up (a second tap on the selected clip); shown only while it stays selected. */
    var actionClipId by mutableStateOf<Long?>(null)
        private set
    val actionBar: Boolean get() = actionClipId != null && actionClipId == selectedClipId

    /** First tap selects (white frame); a second tap on it brings up its action bar (accent frame); a third lets go. */
    fun tapClip(clipId: Long?) {
        // While clips are being picked for a group, a tap on a clip adds it or takes it out; nothing else changes.
        if (groupPick != null) { if (clipId != null) toggleGroupPick(clipId); return }
        if (clipId != null && clipId == selectedClipId) {
            if (actionClipId == clipId) { selectedClipId = null; actionClipId = null } else actionClipId = clipId
        } else {
            selectedClipId = clipId
            actionClipId = null
        }
        cutMarksHidden = false
    }

    /**
     * The "+" marks on the cuts are put away once a clip is moved or trimmed (they sit right where the handles and
     * edges are, so they get in the way); they come back with the next tap anywhere on the timeline.
     */
    var cutMarksHidden by mutableStateOf(false)
        private set

    // ---- trimming ------------------------------------------------------------------

    /** A caption has no file: it trims as a still picture does, either edge out as far as its neighbours allow. */
    private val captionAsset = MediaAsset(CAPTION_ASSET, "", "Caption", 0L, 1920, 1080, 30f, false, false, "image/x-caption")
    private fun assetOf(c: Clip): MediaAsset? = assets[c.assetId] ?: if (c.isCaption) captionAsset else null

    fun trimStart(left: Boolean) {
        val l = selectedClipId?.let(::locate) ?: return
        cutMarksHidden = true
        val a = assetOf(l.clip) ?: return
        pause()
        trimOrig = l
        trimLeft = left
        trimOrigPlayhead = playheadUs
        trimSide = if (left) -1 else 1
        trimBefore = tracks
        updateStill()
        trimProxy = proxies[a.id]
        trimProxy?.let {
            proxyActive = true
            scrubShow(it, if (left) l.clip.inUs else l.clip.outUs - 1, a.width.toFloat() / a.height, l.clip.tfAt(if (left) 0L else l.clip.durationUs - 1), l.clip)
        }
    }

    /** [deltaUs] is the total finger travel since the trim began. The other edge stays where it is. */
    fun trimDrag(fingerUs: Long) {
        val l = trimOrig ?: return
        val orig = l.clip
        val a = assetOf(orig) ?: return
        // The magnet: the edge under the finger is pulled onto a nearby edge (another clip's, the playhead where it is
        // now, the start). The timeline never moves for a trim (except the edge auto-scroll), so these stay put while
        // the finger looks for them. A V0 end moves the clips after it along, so it snaps against the other lanes only.
        val deltaUs = run {
            val v0Right = l.trackId == V0 && !trimLeft
            val moving = if (trimLeft) orig.startUs + fingerUs else orig.endUs + fingerUs
            val edge = nearEdge(moving, orig.id, exceptLane = if (v0Right) V0 else null)
            guide(edge)
            if (edge == null) fingerUs else edge - (if (trimLeft) orig.startUs else orig.endUs)
        }
        val sp = orig.speed
        // The finger moves in timeline time; the source moves at the clip's speed.
        val srcDelta = (deltaUs * sp).toLong()
        if (l.trackId == V0) {
            // Rule 2: on V0 the clip keeps its place and the clips after it follow its new length.
            val longest = if (a.isImage) Long.MAX_VALUE / 4 else a.durationUs
            if (trimLeft) {
                // The left edge follows the finger and the timeline stays still, so what it lines up with stays where it
                // is (the playhead, a cut on another lane). The clip is left where the edge was pulled, a gap before it,
                // until the finger lifts: then V0 closes up again (see [trimEnd]).
                val newIn = (orig.inUs + srcDelta).coerceIn(if (a.isImage) orig.outUs - longest else 0L, orig.outUs - MIN_CLIP_US)
                if (!a.isImage) trimProxy?.let { scrub.show(it, newIn) }
                val moved = orig.copy(inUs = newIn, startUs = orig.startUs + ((newIn - orig.inUs) / sp).toLong())
                tracks = tracks.map { t -> if (t.id != V0) t else t.copy(clips = t.clips.map { if (it.id == orig.id) moved else it }) }
                return
            }
            val updated = run {
                val newOut = (orig.outUs + srcDelta).coerceIn(orig.inUs + MIN_CLIP_US, longest)
                if (!a.isImage) trimProxy?.let { scrub.show(it, newOut - (1_000_000f / a.fps).toLong()) }
                orig.copy(outUs = newOut)
            }
            tracks = tracks.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips.map { if (it.id == orig.id) updated else it })) }
            return
        }
        val others = tracks.first { it.id == l.trackId }.clips.filter { it.id != orig.id }
        val updated = if (a.isImage) {
            // Rule 3: a picture has no source length, so either edge can be pulled out as far as its neighbours allow.
            if (trimLeft) {
                val floor = others.filter { it.endUs <= orig.startUs }.maxOfOrNull { it.endUs } ?: 0L
                val newStart = (orig.startUs + deltaUs).coerceIn(floor, orig.endUs - MIN_CLIP_US)
                orig.copy(startUs = newStart, outUs = orig.inUs + (orig.endUs - newStart))
            } else {
                val ceiling = others.filter { it.startUs >= orig.endUs }.minOfOrNull { it.startUs } ?: Long.MAX_VALUE
                orig.copy(outUs = orig.inUs + ((orig.endUs + deltaUs).coerceIn(orig.startUs + MIN_CLIP_US, ceiling) - orig.startUs))
            }
        } else if (trimLeft) {
            // Not past the start of the source, not past the start of the timeline, not into the clip before.
            val room = orig.startUs - (others.filter { it.endUs <= orig.startUs }.maxOfOrNull { it.endUs } ?: 0L)
            val newIn = (orig.inUs + srcDelta).coerceIn(maxOf(0L, orig.inUs - (room * sp).toLong()), orig.outUs - MIN_CLIP_US)
            trimProxy?.let { scrub.show(it, newIn) }
            orig.copy(inUs = newIn, startUs = orig.startUs + ((newIn - orig.inUs) / sp).toLong())
        } else {
            val nextStart = others.filter { it.startUs >= orig.endUs }.minOfOrNull { it.startUs }
            val maxOut = if (nextStart == null) a.durationUs else minOf(a.durationUs, orig.outUs + ((nextStart - orig.endUs) * sp).toLong())
            val newOut = (orig.outUs + srcDelta).coerceIn(orig.inUs + MIN_CLIP_US, maxOf(orig.inUs + MIN_CLIP_US, maxOut))
            trimProxy?.let { scrub.show(it, newOut - (1_000_000f / a.fps).toLong()) }
            orig.copy(outUs = newOut)
        }
        tracks = withClip(orig.id) { listOf(updated) }
    }

    fun trimEnd() {
        guide(null)
        val l = trimOrig ?: return
        trimOrig = null
        trimSide = 0
        val before = trimBefore
        val now = locate(l.clip.id)?.clip
        if (before != null && now != l.clip) pushUndo(before)
        // A left trim on V0 left a gap before the clip while the finger was down: V0 closes up again now.
        if (l.trackId == V0 && trimLeft) tracks = tracks.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips)) } // in their order on V0, which a trim never changes
        // Rule 7: a trim on V0 moves everything after the clip's old end by the change in length.
        if (l.trackId == V0 && now != null) tracks = ripple(tracks, l.clip.endUs, now.durationUs - l.clip.durationUs)
        apply(tracks)
        settle()
    }

    // ---- transitions and clip animations ---------------------------------------------

    enum class FxSlot { TRANSITION, IN, OUT }
    data class FxTarget(val clipId: Long, val slot: FxSlot)
    /** [clips] says which clip each of the lane's two players is showing, when that is not simply the current one. */
    class LaneFx(val looks: Array<Look?>, val backdrop: androidx.compose.ui.graphics.Color?, val clips: Array<Clip?> = arrayOfNulls(2))

    /**
     * The part of a lane's transition that stays the same from frame to frame: which player is on top, which clip
     * each shows, the backdrop. The preview recomposes only when this changes; the moving part (position, opacity,
     * wipe) is read per frame in the pictures' graphics layers, which costs no recomposition.
     */
    data class LaneFxShape(val z: List<Float>, val looking: List<Boolean>, val backdrop: androidx.compose.ui.graphics.Color?, val clips: List<Clip?>)

    fun laneFxShape(t: Track): LaneFxShape? = laneFx(t)?.let { fx ->
        LaneFxShape(fx.looks.map { it?.z ?: 0f }, fx.looks.map { it != null }, fx.backdrop, fx.clips.toList())
    }

    /** The clip and slot the transition sheet is editing, if it is open. */
    var fxTarget by mutableStateOf<FxTarget?>(null)
        private set
    private var fxBefore: List<Track>? = null
    private var stopAtUs = Long.MAX_VALUE

    /** The clip on the same lane that ends exactly where [c] starts: the other side of a cut. */
    fun clipBefore(c: Clip): Clip? = tracks.firstOrNull { t -> t.clips.any { it.id == c.id } }?.clips?.firstOrNull { it.endUs == c.startUs }

    fun fxOf(t: FxTarget): Fx? = locate(t.clipId)?.clip?.let {
        when (t.slot) {
            FxSlot.TRANSITION -> it.transition
            FxSlot.IN -> it.animIn
            FxSlot.OUT -> it.animOut
        }
    }

    /** A transition may take up to half of the shorter clip on each side of the cut; an animation up to half its clip. */
    fun fxMaxUs(t: FxTarget): Long {
        val c = locate(t.clipId)?.clip ?: return 100_000L
        val room = if (t.slot == FxSlot.TRANSITION) minOf(c.durationUs, clipBefore(c)?.durationUs ?: c.durationUs) else c.durationUs / 2
        return room.coerceIn(100_000L, 5_000_000L)
    }

    /** Between In and Out on the animation sheet, keeping what was done as part of the same visit. */
    fun switchFxSlot(slot: FxSlot) { fxTarget = fxTarget?.copy(slot = slot) }

    fun openFx(clipId: Long, slot: FxSlot) {
        val l = locate(clipId) ?: return
        // Transitions and animations act on pictures, so only clips on video layers have them.
        if (tracks.firstOrNull { it.id == l.trackId }?.pictures != true) return
        if (l.trackId in lockedTracks || (slot == FxSlot.TRANSITION && clipBefore(l.clip) == null)) return
        pause()
        fxBefore = tracks
        fxTarget = FxTarget(clipId, slot)
    }

    private fun writeFx(t: FxTarget, fx: Fx?) {
        tracks = withClip(t.clipId) { c ->
            listOf(
                when (t.slot) {
                    FxSlot.TRANSITION -> c.copy(transition = fx)
                    FxSlot.IN -> c.copy(animIn = fx)
                    FxSlot.OUT -> c.copy(animOut = fx)
                }
            )
        }
        syncLayers(true)
        saveSoon()
    }

    /** Picks a transition (null removes it) and plays it through once so it can be seen. */
    fun setFx(type: String?) {
        val t = fxTarget ?: return
        writeFx(t, type?.let { Fx(it, (fxOf(t)?.durationUs ?: 500_000L).coerceAtMost(fxMaxUs(t)), fxOf(t)?.crossfade ?: true) })
        if (type != null) previewFx()
    }

    fun setCrossfade(on: Boolean) {
        val t = fxTarget ?: return
        val cur = fxOf(t) ?: return
        writeFx(t, cur.copy(crossfade = on))
    }

    fun setFxDuration(us: Long) {
        val t = fxTarget ?: return
        val cur = fxOf(t) ?: return
        writeFx(t, cur.copy(durationUs = us.coerceIn(100_000L, fxMaxUs(t))))
    }

    /** Puts the open transition on every cut of every unlocked lane, shortened where a clip is too short for it. */
    fun applyFxToAllCuts() {
        val t = fxTarget ?: return
        val fx = fxOf(t) ?: return
        if (t.slot != FxSlot.TRANSITION) return
        tracks = tracks.map { tr ->
            if (tr.id in lockedTracks) tr else tr.copy(clips = tr.clips.map { c ->
                val prev = tr.clips.firstOrNull { it.endUs == c.startUs }
                if (prev == null) c else c.copy(transition = fx.copy(durationUs = fx.durationUs.coerceAtMost(minOf(c.durationUs, prev.durationUs))))
            })
        }
        syncLayers(true)
    }

    /** Plays from just before the open transition to just after it, then stops. */
    fun previewFx() {
        val t = fxTarget ?: return
        val c = locate(t.clipId)?.clip ?: return
        val d = fxOf(t)?.durationUs ?: return
        val (from, to) = when (t.slot) {
            FxSlot.TRANSITION -> c.startUs - d / 2 - 500_000L to c.startUs + d / 2 + 350_000L
            FxSlot.IN -> c.startUs - 150_000L to c.startUs + d + 350_000L
            FxSlot.OUT -> c.endUs - d - 500_000L to c.endUs
        }
        seek(from.coerceAtLeast(0L))
        togglePlay()
        stopAtUs = to
    }

    fun closeFx() {
        val before = fxBefore
        fxTarget = null
        fxBefore = null
        if (before != null && before != tracks) pushUndo(before)
        apply(tracks)
    }

    /** True if [us] falls inside a transition on lane [t]. */
    private fun laneFxAt(t: Track, us: Long): Boolean = t.clips.any { c ->
        val tr = c.transition ?: return@any false
        us >= c.startUs - tr.durationUs / 2 && us < c.startUs + tr.durationUs / 2 && t.clips.any { it.endUs == c.startUs }
    }

    /**
     * How lane [t]'s two players are shown right now, or null when it is just showing its current clip.
     * In a transition the player on the clip being left and the one on the clip arriving each get a look.
     */
    fun laneFx(t: Track): LaneFx? {
        val ph = playheadUs
        val active = layerActive[t.id] ?: 0
        for (c in t.clips) {
            val tr = c.transition ?: continue
            val start = c.startUs - tr.durationUs / 2
            if (ph < start || ph >= start + tr.durationUs) continue
            val def = Transitions.byId[tr.type] ?: continue
            if (t.clips.none { it.endUs == c.startUs }) continue
            val p = (ph - start).toFloat() / tr.durationUs
            // Before the cut the active player is still on the old clip; after it, on the new one.
            val leaving = if (ph < c.startUs) active else 1 - active
            val looks = arrayOfNulls<Look>(2)
            looks[leaving] = Look().also { def.out(it, p); it.z = if (def.outOnTop) 1f else 0f }
            looks[1 - leaving] = Look().also { def.into(it, p); it.z = if (def.outOnTop) 0f else 1f }
            val shown = arrayOfNulls<Clip>(2)
            shown[leaving] = t.clips.firstOrNull { it.endUs == c.startUs }
            shown[1 - leaving] = c
            return LaneFx(looks, def.backdrop, shown)
        }
        val c = t.clipAt(ph) ?: return null
        var look: Look? = null
        c.animIn?.let { fx ->
            val def = Transitions.byId[fx.type]
            val into = ph - c.startUs
            if (def != null && into < fx.durationUs) look = Look().also { def.into(it, into.toFloat() / fx.durationUs) }
        }
        c.animOut?.let { fx ->
            val def = Transitions.byId[fx.type]
            val left = c.endUs - ph
            if (def != null && left < fx.durationUs) look = (look ?: Look()).also { def.out(it, 1f - left.toFloat() / fx.durationUs) }
        }
        val only = look ?: return null
        return LaneFx(arrayOfNulls<Look>(2).also { it[active] = only }, null)
    }

    // ---- placing pictures on the canvas ----------------------------------------------

    private var canvasBefore: List<Track>? = null

    /** The selected clip if it is a picture under the playhead, which the canvas can place. */
    fun canvasClip(): Located? {
        val l = selectedClipId?.let(::locate) ?: return null
        if (tracks.firstOrNull { it.id == l.trackId }?.pictures != true || l.trackId in hiddenTracks) return null
        return l.takeIf { playheadUs >= it.clip.startUs && playheadUs < it.clip.endUs }
    }

    /** Video lanes from the highest down, with the clip each shows at the playhead: the order to test touches in. */
    fun canvasStack(): List<Pair<Track, Clip>> =
        tracks.asReversed().filter { it.pictures && it.id !in hiddenTracks && it.id !in lockedTracks }.mapNotNull { t -> t.clipAt(playheadUs)?.let { t to it } }

    fun selectOnCanvas(clipId: Long?) {
        selectedClipId = clipId
    }

    fun canvasEditStart() {
        pause()
        if (canvasBefore == null) canvasBefore = tracks
    }

    /** Where clip [c] sits at the playhead: its keyframes there, or its fixed place. */
    fun shownTf(c: Clip): Tf = if (c.keys.isEmpty()) c.tf else c.tfAt(playheadUs - c.startUs)

    /**
     * Live change during a gesture; [canvasEditEnd] makes it one undo step. On a clip with keyframes, moving it sets the
     * keyframe at the playhead (adding one there if there is none), as in every editor with keyframes.
     */
    fun setTf(clipId: Long, tf: Tf) {
        tracks = withClip(clipId) { c ->
            listOf(
                if (c.keys.isEmpty()) c.copy(tf = tf)
                else c.withKeyAt(playheadUs - c.startUs) { it.copy(x = tf.x, y = tf.y, scale = tf.scale, rot = tf.rot) }
                    .copy(tf = c.tf.copy(cropL = tf.cropL, cropT = tf.cropT, cropR = tf.cropR, cropB = tf.cropB, flipH = tf.flipH, flipV = tf.flipV))
            )
        }
    }

    // ---- keyframes and opacity ---------------------------------------

    /** The picture clip the motion tools act on: the selected one. */
    fun motionClip(): Clip? = selectedClipId?.let(::locate)?.clip?.takeIf { !it.isCaption && assets[it.assetId]?.isAudio == false }

    private fun editMotion(live: Boolean = false, f: (Clip) -> Clip) {
        val c = motionClip() ?: return
        val l = locate(c.id) ?: return
        if (l.trackId in lockedTracks) return
        val ts = withClip(c.id) { listOf(f(it)) }
        if (live) { if (canvasBefore == null) canvasBefore = tracks; tracks = ts } else commit(ts)
    }

    /** One undo step for a slider's whole drag. */
    fun motionEditEnd() = canvasEditEnd()

    /** The keyframe at the playhead on the selected clip, if there is one. */
    fun keyHere(): Key? = motionClip()?.let { c -> if (playheadUs < c.startUs || playheadUs >= c.endUs) null else c.keyNear(c.srcAt(playheadUs - c.startUs)) }

    /** Adds a keyframe at the playhead with what is shown there, or takes away the one that is there. */
    fun toggleKey() {
        val c = motionClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        val here = keyHere()
        editMotion { cl ->
            if (here == null) cl.withKeyAt(playheadUs - cl.startUs) { it }
            else {
                val rest = cl.keys.filter { it.srcUs != here.srcUs }
                // The last keyframe gone: the clip keeps the place and opacity it had there.
                if (rest.isEmpty()) cl.copy(keys = rest, tf = cl.tf.copy(x = here.x, y = here.y, scale = here.scale, rot = here.rot), opacity = here.opacity * cl.opacity)
                else cl.copy(keys = rest)
            }
        }
    }

    /** Moves the playhead to the next (or previous) keyframe of the selected clip. */
    fun jumpKey(forward: Boolean) {
        val c = motionClip() ?: return
        val times = c.keys.map { c.startUs + c.localOf(it) }.filter { it in c.startUs until c.endUs }
        val t = if (forward) times.firstOrNull { it > playheadUs + 1000 } else times.lastOrNull { it < playheadUs - 1000 }
        t?.let { pause(); seek(it) }
    }

    fun setKeyEase(ease: Int) {
        val here = keyHere() ?: return
        editMotion { c -> c.copy(keys = c.keys.map { if (it === here || it.srcUs == here.srcUs) it.copy(ease = ease) else it }) }
    }

    /**
     * The two keyframes the playhead sits between on the selected clip (on a keyframe: the stretch after it, or before
     * it on the last one), or null when there is no such stretch: what the Curve button works on.
     */
    fun curveSegment(): Pair<Key, Key>? {
        val c = motionClip() ?: return null
        if (c.keys.size < 2 || playheadUs < c.startUs || playheadUs >= c.endUs) return null
        val local = playheadUs - c.startUs
        val ks = c.keys
        val tol = 20_000L
        val i = ks.indexOfLast { c.localOf(it) <= local + tol }
        return when {
            i < 0 -> null
            i < ks.size - 1 -> ks[i] to ks[i + 1]
            abs(c.localOf(ks[i]) - local) <= tol -> ks[i - 1] to ks[i]
            else -> null
        }
    }

    /** The keyframe (by its source time) whose curve the Curve sheet is editing; null when the sheet is shut. */
    var curveKeySrc by mutableStateOf<Long?>(null)
        private set

    fun openCurve() { canvasEditEnd(); curveKeySrc = curveSegment()?.first?.srcUs }

    /** Shuts the Curve sheet: [keep] makes what was picked one undo step, else the curve goes back to how it was. */
    fun closeCurve(keep: Boolean = true) {
        if (isPlaying) pause()
        if (keep) canvasEditEnd() else canvasBefore?.let { b -> canvasBefore = null; apply(b) }
        curveKeySrc = null
    }

    /** The stretch the sheet is editing, as it is now; null once either end has gone. */
    fun curveEditing(): Pair<Key, Key>? {
        val src = curveKeySrc ?: return null
        val c = motionClip() ?: return null
        val i = c.keys.indexOfFirst { it.srcUs == src }
        return if (i < 0 || i >= c.keys.size - 1) null else c.keys[i] to c.keys[i + 1]
    }

    /** Sets the edited stretch's curve (null: back to the keyframe's own); kept, as one undo step, when the sheet is closed with ✓. */
    fun setCurve(k: KCurve?) {
        val src = curveKeySrc ?: return
        editMotion(live = true) { c -> c.copy(keys = c.keys.map { if (it.srcUs == src) it.copy(curve = k) else it }) }
    }

    /** The edited stretch on the timeline, as (start, end) times. */
    fun curveSpan(): Pair<Long, Long>? {
        val (a, b) = curveEditing() ?: return null
        val c = motionClip() ?: return null
        return (c.startUs + c.localOf(a)) to (c.startUs + c.localOf(b))
    }

    /** Plays the edited stretch once, keyframe to keyframe; pauses when playing. */
    fun previewCurve(fromStart: Boolean = false) {
        if (isPlaying) { pause(); if (!fromStart) return }
        val (from, to) = curveSpan() ?: return
        seek(if (!fromStart && playheadUs in from until to - 40_000L) playheadUs else from)
        togglePlay()
        stopAtUs = to
    }

    /** Puts the playhead at [t] (0..1) through the edited stretch. */
    fun seekCurve(t: Float) {
        val (from, to) = curveSpan() ?: return
        if (isPlaying) pause()
        seek(from + ((to - from) * t.coerceIn(0f, 1f)).toLong())
    }

    fun clearKeys() = editMotion { c -> c.copy(tf = c.tfAt(playheadUs - c.startUs), keys = emptyList()) }

    /** A slow push in with a drift, from the clip's start to its end (photos: the Ken Burns look). */
    fun kenBurns(zoomIn: Boolean) = editMotion { c ->
        val a = c.srcAt(0L)
        val b = c.srcAt((c.durationUs - 1).coerceAtLeast(0L))
        val s0 = c.tf.scale * (if (zoomIn) 1f else 1.18f)
        val s1 = c.tf.scale * (if (zoomIn) 1.18f else 1f)
        c.copy(keys = listOf(Key(a, c.tf.x, c.tf.y, s0, c.tf.rot, 1f, Ease.SMOOTH), Key(b, c.tf.x + 0.03f, c.tf.y - 0.02f, s1, c.tf.rot, 1f, Ease.SMOOTH)))
    }

    /** Opacity: the keyframe's at the playhead when the clip has keyframes, else the whole clip's. */
    fun setOpacity(v: Float, live: Boolean) = editMotion(live) { c ->
        if (c.keys.isEmpty()) c.copy(opacity = v.coerceIn(0f, 1f)) else c.withKeyAt(playheadUs - c.startUs) { it.copy(opacity = v.coerceIn(0f, 1f)) }
    }

    // ---- camera tracker -------------------------------------------------------------------------------------------

    var trackOpen by mutableStateOf(false)
        private set

    /** 0 nothing tracked yet, 1 tracking, 2 tracked, 3 solving, 4 solved. */
    var trackStage by mutableStateOf(0)
        private set
    var trackProgress by mutableStateOf(0f)
        private set
    var trackFrame by mutableStateOf(0)
    var trackSelected by mutableStateOf(-1)

    /** The lens's horizontal field of view in degrees; 0 lets the solve try several. */
    var trackHfov by mutableStateOf(0f)
    var trackSeconds by mutableStateOf(0f)
        private set
    var trackError by mutableStateOf<String?>(null)
        private set
    var trackSolve by mutableStateOf<CamSolve?>(null)
        private set

    /** Bumped when the tracker has something new to draw. */
    var trackTick by mutableStateOf(0)
        private set
    var tracker by mutableStateOf<CamTracker?>(null)
        private set
    private var trackStop = java.util.concurrent.atomic.AtomicBoolean(false)
    private var trackClip: Clip? = null

    /** Opens the camera tracker on the selected clip. */
    fun openTracker() {
        val c = selectedClipId?.let(::locate)?.clip ?: return
        if (c.isCaption || assets[c.assetId] == null) return
        pause()
        if (trackStage != 1 && trackStage != 3 && trackClip?.id != c.id) { trackReset(); trackClip = c }
        if (trackClip == null) trackClip = c
        trackOpen = true
    }

    /** Shuts the page; tracking that is running goes on in the background. */
    fun closeTracker() { trackOpen = false }

    fun trackReset() {
        if (trackStage == 1 || trackStage == 3) return
        tracker?.release()
        tracker = null
        trackStage = 0; trackProgress = 0f; trackSolve = null; trackSelected = -1; trackFrame = 0; trackError = null; trackSeconds = 0f
        trackTick++
    }

    fun trackCancel() { trackStop.set(true) }

    /** Follows points through the clip, frame by frame, without holding the video in memory. */
    fun trackAnalyse() {
        if (trackStage == 1 || trackStage == 3) return
        val c = trackClip ?: return
        val a = assets[c.assetId] ?: return
        if (!CamTrackNative.available) { trackError = "The camera tracker needs a 64-bit ARM phone."; return }
        trackReset()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        trackStop = stop
        trackStage = 1
        val app = getApplication<Application>()
        val t0 = System.nanoTime()
        cinemaServiceOn = true
        ProxyJob.title = "Camera tracking"; ProxyJob.name = a.name; ProxyJob.percent = 0
        ProxyJob.beat = android.os.SystemClock.elapsedRealtime()
        ProxyService.start(app)
        val span = (c.outUs - c.inUs).coerceAtLeast(1L)
        viewModelScope.launch(Dispatchers.Default) {
            var made: CamTracker? = null
            val failure = runCatching {
                CamTracker.analyse(
                    app, android.net.Uri.parse(a.uri), c.inUs, c.outUs, 640, 600, 15f, 3000, stop,
                    { t -> made = t; tracker = t },
                    { _, f, pts ->
                        val p = ((pts - c.inUs).toFloat() / span).coerceIn(0f, 1f)
                        trackProgress = p; trackFrame = f; trackTick++
                        ProxyJob.percent = (p * 100).toInt(); ProxyJob.beat = android.os.SystemClock.elapsedRealtime()
                    },
                )
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                cinemaServiceOn = false
                if (jobAssetId == -1) ProxyService.stop(app)
                val t = made
                trackSeconds = (System.nanoTime() - t0) / 1e9f
                trackStage = if ((t?.frames ?: 0) >= 2) 2 else 0
                if (failure != null) trackError = failure.message ?: "Tracking failed."
                else if ((t?.frames ?: 0) < 2) trackError = "No frames could be tracked."
                trackFrame = 0
                trackTick++
            }
        }
    }

    /** Works out how the camera moved between the tracked frames. */
    fun trackSolveRun() {
        val t = tracker ?: return
        if (trackStage != 2 && trackStage != 4) return
        trackStage = 3
        trackError = null
        val fov = trackHfov
        viewModelScope.launch(Dispatchers.Default) {
            val r = runCatching { t.solve(fov) }
            withContext(Dispatchers.Main) {
                val s = r.getOrNull()
                trackSolve = s
                trackStage = if (s != null) 4 else 2
                if (s == null) trackError = r.exceptionOrNull()?.message ?: "The camera could not be solved from these tracks."
                trackTick++
            }
        }
    }

    /** Takes the selected point out of the solve; the camera has to be solved again. */
    fun trackRejectSelected() {
        val t = tracker ?: return
        if (trackSelected < 0 || trackStage == 1 || trackStage == 3) return
        t.reject(trackSelected)
        trackSelected = -1
        trackSolve = null
        if (trackStage == 4) trackStage = 2
        trackTick++
    }

    // ---- 3D camera ------------------------------------------------------------------------------------------------

    /** True while the 3D panel is open. */
    var cam3Open by mutableStateOf(false)
        private set
    private var camBefore: Camera3? = null

    fun openCam3() {
        canvasEditEnd()
        pause()
        camBefore = meta.cam
        cam3Open = true
    }

    /** Shuts the panel: [keep] makes the layer changes one undo step; else they and the camera go back as they were. */
    fun closeCam3(keep: Boolean) {
        if (keep) canvasEditEnd() else {
            canvasBefore?.let { b -> canvasBefore = null; apply(b) }
            camBefore?.let { meta = meta.copy(cam = it) }
        }
        camBefore = null
        cam3Open = false
        saveSoon()
    }

    /** The clip the panel works on: the selected picture or text. */
    fun cam3Clip(): Clip? = selectedClipId?.let(::locate)?.clip?.takeIf { it.isCaption || assets[it.assetId]?.isAudio == false }

    /** Makes the selected clip a 3D layer ([p] set) or flat again (null), shown at once. */
    fun setP3(p: P3?) {
        val c = cam3Clip() ?: return
        if (locate(c.id)?.trackId in lockedTracks) return
        val ts = withClip(c.id) { listOf(it.copy(p3 = p)) }
        if (canvasBefore == null) canvasBefore = tracks
        tracks = ts
    }

    /** Changes the camera at the playhead: its keyframe there is made, or changed. */
    fun camSet(f: (CamKey) -> CamKey) {
        val k = f(meta.cam.at(playheadUs)).copy(us = playheadUs)
        meta = meta.copy(cam = meta.cam.withKey(k))
        saveSoon()
    }

    fun camDeleteKey() { meta = meta.copy(cam = meta.cam.without(playheadUs)); saveSoon() }

    fun camClear() { meta = meta.copy(cam = Camera3()); saveSoon() }

    /** Puts a ready-made camera move over the selected clip, or over the whole timeline when none is selected. */
    fun camPreset(name: String) {
        val c = cam3Clip()
        val from = c?.startUs ?: 0L
        val to = c?.endUs ?: (tracks.maxOfOrNull { it.endUs } ?: 0L)
        meta = meta.copy(cam = Camera3.preset(name, from, to))
        saveSoon()
    }

    // ---- lens and camera effects (used by LensDock, EditorScreen, EditorMotion: keep) -----------------------------

    /** True while the Lens panel is open. */
    var lensOpen by mutableStateOf(false)
        private set

    /** Held down on "before" in the Lens panel: the preview shows the picture without lens effects. */
    var lensCompare by mutableStateOf(false)

    /** The clip the panel works on: the selected picture or video. */
    fun lensClip(): Clip? = selectedClipId?.let(::locate)?.clip?.takeIf { !it.isCaption && assets[it.assetId]?.isAudio == false }

    fun openLens(): Boolean {
        if (lensClip() == null) { say("Pick a picture or video clip first"); return false }
        canvasEditEnd()
        pause()
        lensOpen = true
        return true
    }

    /** Shuts the panel: [keep] makes the changes one undo step; else they go back as they were. */
    fun closeLens(keep: Boolean) {
        if (keep) canvasEditEnd() else canvasBefore?.let { b -> canvasBefore = null; apply(b) }
        lensOpen = false
        lensCompare = false
        saveSoon()
    }

    /** Changes the selected clip's camera and lens effects, shown at once; [f] gets the current ones (null: none) and gives the new. */
    fun lensEdit(f: (Lens?) -> Lens?) {
        val c = lensClip() ?: return
        if (locate(c.id)?.trackId in lockedTracks) return
        val ts = withClip(c.id) { listOf(it.copy(lens = f(it.lens))) }
        if (canvasBefore == null) canvasBefore = tracks
        tracks = ts
    }

    /** The effects to draw for [c] (null: none, all switched off, or comparing with the original). */
    fun lensFor(c: Clip?): Lens? = c?.lens?.takeIf { it.active && !lensCompare }?.also { it.uri = assets[c.assetId]?.uri }

    /** The source time shown at the playhead, which is what keyframes and the effects run on. */
    fun lensSrcNow(c: Clip): Long = srcShown(c)

    /** True when the clip has a depth map from Cinema DOF, so lenses can focus and scale by depth. */
    fun lensHasDepth(c: Clip): Boolean {
        cinemaProgress // read, so the panel updates when a scan finishes
        return assets[c.assetId]?.uri?.let { LensScan.scanned(getApplication(), it) } == true
    }

    /** Depth map and AI subject tracking for the clip, using Cinema's analysis without switching Cinema DOF on. */
    fun lensScanClip() { lensClip()?.let { analyseCinema(it.id) } }

    // ---- blend ----------------------------------------------------------------------------------------------------

    /** The clip whose Blend sheet is open; null when shut. */
    var blendClipId by mutableStateOf<Long?>(null)
        private set

    fun openBlend() {
        val c = motionClip() ?: return
        canvasEditEnd()
        pause()
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs + c.durationUs / 2)
        blendClipId = c.id
    }

    /** Shuts the sheet: [keep] makes the changes one undo step, else they are all taken back. */
    fun closeBlend(keep: Boolean) {
        if (keep) canvasEditEnd() else canvasBefore?.let { b -> canvasBefore = null; apply(b) }
        blendClipId = null
    }

    /** The clip the sheet works on, as it is now. */
    fun blendClip(): Clip? = blendClipId?.let(::locate)?.clip

    /** Sets the mode, shown at once; kept (one undo step with the opacity) when the sheet is closed with ✓. */
    fun setBlend(mode: Int) {
        val id = blendClipId ?: return
        if (locate(id)?.trackId in lockedTracks) return
        val ts = withClip(id) { listOf(it.copy(blend = mode.coerceIn(0, Blend.COUNT - 1))) }
        if (canvasBefore == null) canvasBefore = tracks
        tracks = ts
    }

    /**
     * What is under the clip at the playhead: the picture on the nearest lane below that shows one there (null: only
     * the black canvas). The mode tiles mix the clip's frame with it.
     */
    fun blendBelow(): Clip? {
        val id = blendClipId ?: return null
        val l = locate(id) ?: return null
        val at = playheadUs.coerceIn(l.clip.startUs, l.clip.endUs - 1)
        val i = tracks.indexOfFirst { it.id == l.trackId }
        for (j in i - 1 downTo 0) {
            val t = tracks[j]
            if (!t.pictures || t.id in hiddenTracks) continue
            t.clipAt(at)?.takeIf { !it.isCaption }?.let { return it }
        }
        return null
    }

    /** The source time [c] shows at the playhead (its first frame if the playhead is outside it), for its tile picture. */
    fun srcShown(c: Clip): Long = c.srcAt((playheadUs - c.startUs).coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))

    fun shownOpacity(c: Clip): Float = if (c.keys.isEmpty()) c.opacity else c.opacityAt(playheadUs - c.startUs)


    fun canvasEditEnd() {
        val before = canvasBefore ?: return
        canvasBefore = null
        if (before != tracks) {
            pushUndo(before)
            apply(tracks)
        }
    }

    /**
     * Sizes the selected picture, as cropped and turned, to the canvas and centres it: [cover] fills the
     * canvas (cutting off what overhangs), otherwise the whole picture fits inside it, with bars where the
     * shapes differ. Crop, quarter turns and mirroring are kept.
     */
    private fun placeToCanvas(cover: Boolean) {
        val l = canvasClip() ?: return
        val a = assets[l.clip.assetId] ?: return
        val t = l.clip.tf
        val ca = meta.aspect
        // Work in canvas units: width ca, height 1.
        val base = CanvasGeoMath.base(ca, 1f, a.width.toFloat() / a.height.coerceAtLeast(1), meta.scaling == "Fill")
        var cw = base.first * (1f - t.cropL - t.cropR)
        var chh = base.second * (1f - t.cropT - t.cropB)
        val quarter = ((t.rot / 90f).roundToInt() % 4 + 4) % 4
        val rot = quarter * 90f
        if (quarter % 2 == 1) cw = chh.also { chh = cw }
        val k = centreScaleOf(l.clip)
        val s = (if (cover) maxOf(ca / cw, 1f / chh) else minOf(ca / cw, 1f / chh)) / k
        // The middle of the kept part, from the middle of the picture, then turned and scaled as shown.
        val dx = (t.cropL - t.cropR) / 2f * base.first
        val dy = (t.cropT - t.cropB) / 2f * base.second
        val r = Math.toRadians(rot.toDouble())
        val ss = s * k
        val ox = ((dx * kotlin.math.cos(r) - dy * kotlin.math.sin(r)) * ss).toFloat()
        val oy = ((dx * kotlin.math.sin(r) + dy * kotlin.math.cos(r)) * ss).toFloat()
        canvasEditStart()
        setTf(l.clip.id, t.copy(scale = s, rot = rot, x = -ox / ca, y = -oy))
        canvasEditEnd()
    }

    fun fitCanvas() = placeToCanvas(cover = false)

    fun fillCanvas() = placeToCanvas(cover = true)

    // ---- colour ----------------------------------------------------------------------

    /** The Color page is open. The editor's tools and timeline give way to scopes, wheels and a scrub-only timeline. */
    var colorOpen by mutableStateOf(false)
        private set
    /** Shows every picture ungraded, to compare. */
    var colorBypass by mutableStateOf(false)
    var scopeSettings by mutableStateOf(ScopeSettings())
        private set
    /** The latest scope picture, and how the scope area should be laid out. */
    var scopeImage by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
        private set
    @Volatile private var scopesWanted = false
    var scopeOptionsOpen by mutableStateOf(false)
    /** The scope drawn tall, at the cost of room for the controls. */
    var scopeBig by mutableStateOf(false)
    private val scopes = ScopeEngine { bmp -> if (colorOpen) scopeImage = bmp.asImageBitmap() }
    private var gradeBefore: List<Track>? = null

    /** Light levels of the picture the scopes see (for the HDR scope). */
    var scopeStats by mutableStateOf<ScopeEngine.Stats?>(null)
        private set

    init {
        GradeGl.scopeSink = { buf, w, h -> if (scopesWanted) scopes.submit(buf, w, h) }
        scopes.onStats = { scopeStats = it }
    }

    fun setScopes(s: ScopeSettings) {
        scopeSettings = s
        syncScopes()
    }

    /** The scope engine is told what the read-back signal is (HDR PQ or SDR) and the peaks to mark. */
    private fun syncScopes() {
        val s = scopeSettings.copy(hdr = hdrPreview, peakNits = meta.masterNits, screenNits = GradeGl.displayPeak.toInt())
        if (s != scopes.settings) scopes.settings = s
    }

    /**
     * The clip being graded: the selected picture if the playhead is on it (so a lower layer can be graded too),
     * otherwise the picture on top at the playhead, as in Resolve.
     */
    val gradeTarget: Located? by androidx.compose.runtime.derivedStateOf {
        // Derived: while the playhead runs through one clip nothing that shows its grade is built again, frame after frame.
        val sel = selectedClipId?.let(::locate)
        if (sel != null && tracks.firstOrNull { it.id == sel.trackId }?.pictures == true &&
            playheadUs >= sel.clip.startUs && playheadUs < sel.clip.endUs
        ) sel
        else topVideoAt(playheadUs)
    }

    /** The picture on top at the playhead (the one the still and scrub frames stand in for). */
    val topClip: Clip? get() = topVideoAt(playheadUs)?.clip

    /** The top picture the preview holds: as [topClip], and at the very end of a clip still that clip, not none. */
    val shownTopClip: Clip?
        get() = topClip ?: tracks.asReversed().firstOrNull { it.pictures && it.id !in hiddenTracks && it.shownAt(playheadUs) != null }?.shownAt(playheadUs)

    /** The grade a lane's picture is shown with right now (null: as it is), for the preview. */
    fun gradeFor(c: Clip?): Grade? = if (colorBypass || c == null) null else c.grade

    /** Which preview picture feeds the scopes: the one showing the clip being graded. */
    fun scopeKey(): String? {
        if (!colorOpen) return null
        val t = gradeTarget ?: return null
        val top = topVideoAt(playheadUs)
        if (top?.clip?.id == t.clip.id) {
            if (showProxy) return "scrub"
            if (stillVisible) return "still"
        }
        return "L${t.trackId}-${layerActive[t.trackId] ?: 0}"
    }

    fun openColor() {
        if (colorOpen) return
        val t = gradeTarget
        if (t != null) selectedClipId = t.clip.id
        colorOpen = true
        scopesWanted = true
        scopes.redraw()
    }

    fun closeColor() {
        gradeEnd()
        gradeGroup = emptySet()
        colorOpen = false
        scopesWanted = false
        colorBypass = false
        GradeGl.scopeTag = null
    }

    /** Starts one change to the grade (a drag, a reset…); [gradeEnd] makes it one undo step. */
    fun gradeStart() {
        if (gradeBefore == null) gradeBefore = tracks
    }

    /** Live: the preview redraws straight away, nothing is reloaded or saved until the change ends. */
    fun setGrade(update: (Grade) -> Grade) {
        val l = gradeTarget ?: return
        if (l.trackId in lockedTracks) return
        val g = update(l.clip.grade)
        if (g == l.clip.grade) return
        var ts = withClip(l.clip.id) { listOf(it.copy(grade = g)) }
        // Every other clip in the group gets the same change, applied to its own grade.
        for (id in gradeGroup) {
            if (id == l.clip.id) continue
            val other = locate(id) ?: continue
            if (other.trackId in lockedTracks) continue
            tracks = ts
            ts = withClip(id) { listOf(it.copy(grade = update(it.grade))) }
        }
        tracks = ts
    }

    /** Clips graded together with the one under the playhead (long-press clips on the Color page's timeline). */
    var gradeGroup by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** Adds [clipId] to the group, or takes it out; the clip being graded joins it first. */
    fun toggleGradeGroup(clipId: Long) {
        val base = if (gradeGroup.isEmpty()) setOfNotNull(gradeTarget?.clip?.id) else gradeGroup
        gradeGroup = if (clipId in base) base - clipId else base + clipId
        if (gradeGroup.size <= 1) gradeGroup = emptySet()
    }

    fun clearGradeGroup() {
        gradeGroup = emptySet()
    }

    fun gradeEnd() {
        val before = gradeBefore ?: return
        gradeBefore = null
        if (before == tracks) return
        pushUndo(before)
        canUndo = true
        canRedo = false
        saveSoon()
    }

    /** One step, for taps: a reset or a preset. */
    fun gradeOnce(update: (Grade) -> Grade) {
        gradeStart()
        setGrade(update)
        gradeEnd()
    }

    // ---- copying grades, presets ---------------------------------------------------------

    private val gradePrefs get() = getApplication<Application>().getSharedPreferences("grades", 0)

    /** The grade copied last (kept across projects and restarts); null: none. */
    var copiedGrade by mutableStateOf(runCatching { gradePrefs.getString("copied", null)?.let { Grade.fromJson(org.json.JSONObject(it)) } }.getOrNull())
        private set

    /** Saved grade presets, by name, newest first. */
    var gradePresets by mutableStateOf(loadPresets())
        private set

    private fun loadPresets(): List<Pair<String, Grade>> = runCatching {
        val a = org.json.JSONArray(getApplication<Application>().getSharedPreferences("grades", 0).getString("presets", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("n") to Grade.fromJson(o.getJSONObject("g")) } }
    }.getOrDefault(emptyList())

    private fun gradeSource(): Clip? = gradeTarget?.clip ?: selectedClipId?.let(::locate)?.clip

    /** Which parts of [copiedGrade] were copied (see [GradeParts]); null: all of it. */
    var copiedParts by mutableStateOf(gradePrefs.getString("copiedParts", null)?.split(',')?.toSet())
        private set

    /** The grade the part picker is choosing from; null: it is shut. */
    var partsFrom by mutableStateOf<Grade?>(null)
        private set
    var partsRaw = false
        private set

    /** Opens the part picker on the clip being graded, or the selected one. */
    fun openCopyParts() {
        val c = gradeSource() ?: return
        if (isPlaying) pause()
        partsRaw = assets[c.assetId]?.isRaw == true
        partsFrom = c.grade
    }

    fun closeCopyParts() { partsFrom = null }

    /** Copies the grade: all of it, or only [parts]. */
    fun copyGrade(parts: Set<String>? = null) {
        val g = partsFrom?.takeIf { parts != null } ?: gradeSource()?.grade ?: return
        copiedGrade = g
        copiedParts = parts
        gradePrefs.edit().putString("copied", g.toJson().toString()).apply { if (parts == null) remove("copiedParts") else putString("copiedParts", parts.joinToString(",")) }.apply()
        tell(if (parts == null) "Grade copied" else "${parts.size} part${if (parts.size == 1) "" else "s"} copied")
    }

    /** Pastes the copied grade, or the copied parts of it, onto the clip being graded (and its group), or the selected clip. */
    fun pasteGrade() {
        val g = copiedGrade ?: return
        val parts = copiedParts
        if (gradeTarget != null) gradeOnce { GradeParts.apply(g, it, parts) }
        else {
            val c = selectedClipId?.let(::locate) ?: return
            if (c.trackId in lockedTracks) return
            commit(withClip(c.clip.id) { listOf(it.copy(grade = GradeParts.apply(g, it.grade, parts))) })
        }
        tell(if (parts == null) "Grade pasted" else "${parts.size} part${if (parts.size == 1) "" else "s"} pasted")
    }

    /** Every picture clip gets this clip's grade. */
    fun gradeToAll() {
        val g = gradeSource()?.grade ?: return
        commit(tracks.map { t -> if (!t.pictures || t.id in lockedTracks) t else t.copy(clips = t.clips.map { it.copy(grade = g) }) })
        tell("Grade applied to every clip")
    }

    fun saveGradePreset(name: String) {
        val g = gradeSource()?.grade ?: return
        gradePresets = (listOf(name.ifBlank { "Look ${gradePresets.size + 1}" } to g) + gradePresets.filter { it.first != name }).take(40)
        gradePrefs.edit().putString("presets", org.json.JSONArray().apply { gradePresets.forEach { (n, gr) -> put(org.json.JSONObject().put("n", n).put("g", gr.toJson())) } }.toString()).apply()
    }

    fun deleteGradePreset(name: String) {
        gradePresets = gradePresets.filter { it.first != name }
        gradePrefs.edit().putString("presets", org.json.JSONArray().apply { gradePresets.forEach { (n, gr) -> put(org.json.JSONObject().put("n", n).put("g", gr.toJson())) } }.toString()).apply()
    }

    /** Moves the playhead into [clipId] (from the Color page's timeline), so it becomes the clip being graded. */
    fun gradeClip(clipId: Long) {
        val l = locate(clipId) ?: return
        selectedClipId = clipId
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs + l.clip.durationUs / 2)
    }

    // ---- reverse ---------------------------------------------------------------------

    /** Reversals being made, as clip id → progress 0..1, for the timeline to show on the clip. */
    var reversing by mutableStateOf<Map<Long, Float>>(emptyMap())
        private set
    private val reverseJobs = HashMap<Long, kotlinx.coroutines.Job>()

    /** A short message for the screen to show once, with a counter so the same text can show again. */
    var notice by mutableStateOf<Pair<Int, String>?>(null)
        private set
    /** A short note to the user. */
    fun say(text: String) = tell(text)

    private fun tell(text: String) {
        notice = (notice?.first ?: 0) + 1 to text
    }

    /** True when the selected clip plays backwards. */
    val selectedReversed: Boolean get() = selectedClipId?.let(::locate)?.let { assets[it.clip.assetId]?.isReversed } == true

    /**
     * The Reverse tool. A forwards clip is switched to a reversed copy of the part it uses, made in the background
     * the first time (the clip shows the progress, and can be edited meanwhile); a reversed clip goes back to its
     * original. Either way it is one undo step, and placement, sound settings and speed stay as they were. Tapping
     * again while a copy is being made stops it.
     */
    fun reverseSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (a.isImage) return
        reverseJobs[c.id]?.let { job ->
            job.cancel()
            reverseJobs.remove(c.id)
            reversing = reversing - c.id
            tell("Reverse stopped")
            return
        }
        if (a.isReversed) {
            val orig = assets[a.reverseOf] ?: return
            commit(withClip(c.id) { listOf(flipped(it, a, orig)) })
            tell("Playing forwards")
            return
        }
        // A reversed copy that already covers this range is reused.
        assets.values.firstOrNull { it.reverseOf == a.id && it.revInUs <= c.inUs && it.revOutUs >= c.outUs }?.let { r ->
            commit(withClip(c.id) { listOf(flipped(it, a, r)) })
            tell("Reversed")
            return
        }
        val app = getApplication<Application>()
        val from = c.inUs
        val to = c.outUs
        val dir = File(app.filesDir, "reversed").apply { mkdirs() }
        val out = File(dir, "${a.uri.hashCode().toUInt()}_${from}_$to.${if (a.isAudio) "m4a" else "mp4"}")
        val src = Uri.parse(originalOf(a))
        val project = projectId
        reversing = reversing + (c.id to 0f)
        // Started only once it is on record, so the finally block below can tell it is the current job.
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                if (!out.exists()) Reverser.reverse(app, src, a, from, to, out) { p ->
                    main.post { if (c.id in reversing) reversing = reversing + (c.id to p) }
                }
                val uri = Uri.fromFile(out)
                val probed = withContext(Dispatchers.IO) {
                    MediaProbe.probe(app, uri)?.let { if (it.isAudio) it else it.copy(tier = DeviceProfiler.profile(app, uri, it).tier) }
                } ?: throw Reverser.Failed("The reversed copy could not be read")
                if (projectId != project) return@launch
                val r = probed.copy(
                    id = (assets.keys.maxOrNull() ?: 0) + 1, name = a.name, reverseOf = a.id, revInUs = from, revOutUs = to,
                    durationUs = minOf(probed.durationUs.takeIf { it > 0 } ?: (to - from), to - from),
                )
                assets = assets + (r.id to r)
                proxyBuilder.enqueue(r)
                waves.request(r)
                // The clip may have been trimmed or moved meanwhile; whatever it is now is what gets reversed.
                val now = locate(c.id)
                if (now != null && now.clip.assetId == a.id) {
                    commit(withClip(c.id) { listOf(flipped(it, a, r)) })
                    tell("Reversed")
                } else save()
            } catch (e: kotlinx.coroutines.CancellationException) {
                out.delete()
                throw e
            } catch (e: Exception) {
                out.delete()
                tell((e as? Reverser.Failed)?.message ?: "Couldn't reverse this clip")
            } finally {
                if (reverseJobs[c.id] === coroutineContext[kotlinx.coroutines.Job]) {
                    reverseJobs.remove(c.id)
                    reversing = reversing - c.id
                }
            }
        }
        reverseJobs[c.id] = job
        job.start()
    }

    /**
     * [c] moved from [from] onto [to], where one of the two is the reversed copy of the other: the same stretch of
     * picture, counted from the other end. Time t in the copy is revOut - t in the original.
     */
    private fun flipped(c: Clip, from: MediaAsset, to: MediaAsset): Clip {
        val rev = if (to.isReversed) to else from
        val len = rev.durationUs
        val (lo, hi) = if (to.isReversed) 0L to len else rev.revInUs to rev.revOutUs
        // The same formula works both ways round.
        val ni = (rev.revOutUs - c.outUs).coerceIn(lo, hi)
        val no = (rev.revOutUs - c.inUs).coerceIn(lo, hi).coerceAtLeast(ni + MIN_CLIP_US)
        return c.copy(assetId = to.id, inUs = ni, outUs = no, beats = c.beats.map { rev.revOutUs - it }.filter { it >= 0L }.sorted())
    }

    // ---- sound -----------------------------------------------------------------------

    /** The clip whose Sound page is open, and the project as it was when it opened (for cancel and undo). */
    var soundClipId by mutableStateOf<Long?>(null)
        private set

    /** The Sound page plays every sound (true) or only the clip being worked on (false, the default). */
    var soundHearAll by mutableStateOf(false)
        private set
    fun chooseSoundHearAll(all: Boolean) {
        if (all == soundHearAll) return
        soundHearAll = all
        syncLayers(false) // the gains change at once, playing or not
    }
    /** "Hear clip" is playing: the clip alone, until playback stops. */
    var hearingClip = false
        private set
    /** The clip the Sound page is on, for hearing it alone. */
    private val soundSolo: Clip? get() = soundClipId?.let(::locate)?.clip

    /**
     * Where the Sound page is: its tab, the effect open in the Effects tab, and Remove silence's settings. Kept here,
     * not in the page, so turning the phone or resizing the window (which builds the page again in another layout)
     * never loses them.
     */
    var soundTab by mutableStateOf("MIX")
    var soundFxOpen by mutableStateOf<String?>(null)
    var silenceDb by mutableFloatStateOf(-40f)
    var silenceMinMs by mutableFloatStateOf(500f)
    var silencePadMs by mutableFloatStateOf(120f)

    /** The upright Sound page: the share of its height the controls take (the timeline gets the rest). */
    var soundControlsFraction by mutableFloatStateOf(0.62f)

    /** In the Sound page, the picture area shows the clip's waveform (true) instead of the picture. */
    var soundWaveInPicture by mutableStateOf(false)
    private var soundBefore: List<Track>? = null

    fun openSound(): Boolean {
        val l = selectedClipId?.let(::locate) ?: return false
        if (l.trackId in lockedTracks) return false
        pause()
        soundBefore = tracks
        soundClipId = l.clip.id
        return true
    }

    /**
     * Other clips playing this clip's sound at the same moment: the extracted copy of a video's sound, or the
     * video an extracted copy came from. With both sounding, a change to one is drowned out by the other.
     */
    fun sameSoundElsewhere(clipId: Long): List<Located> {
        val l = locate(clipId) ?: return emptyList()
        val c = l.clip
        return tracks.flatMap { t -> t.clips.map { Located(t.id, it, it.startUs) } }.filter { o ->
            o.clip.id != c.id && o.clip.assetId == c.assetId && !o.clip.snd.muted && o.trackId !in mutedTracks &&
                o.clip.speed == c.speed && abs((o.clip.startUs - o.clip.inUs / o.clip.speed) - (c.startUs - c.inUs / c.speed)) < 1000f &&
                o.clip.startUs < c.endUs && o.clip.endUs > c.startUs
        }
    }

    /** Mutes the other copies of the open clip's sound (from the Sound page), in the same undo step. */
    fun muteSameSoundElsewhere() {
        val id = soundClipId ?: return
        val others = sameSoundElsewhere(id).map { it.clip.id }.toSet()
        tracks = tracks.map { t -> t.copy(clips = t.clips.map { if (it.id in others) it.copy(snd = it.snd.copy(muted = true)) else it }) }
        syncLayers(false)
    }

    /** A live change from the Sound page; heard straight away, one undo step when the page is closed. */
    fun setSnd(update: (Snd) -> Snd) {
        val id = soundClipId ?: return
        tracks = withClip(id) { listOf(it.copy(snd = update(it.snd))) }
        syncLayers(false)
    }

    /**
     * The Sound page moves on to another clip's sound (picked on its own timeline). Everything changed on the page,
     * across every clip, stays one undo step, and the cross still puts all of it back.
     */
    fun switchSound(id: Long) {
        val l = locate(id) ?: return
        if (l.trackId in lockedTracks || soundClipId == id) return
        pause()
        soundClipId = id
        selectedClipId = id
    }

    /** The clips whose sound can be edited, lane by lane (top lane first): video with sound, and sound clips. */
    val soundLanes: List<Pair<Track, List<Clip>>>
        get() = tracks.asReversed().filter { !it.captions }.mapNotNull { t ->
            val cs = t.clips.filter { c -> assets[c.assetId]?.let { it.hasAudio || it.isAudio } == true }
            if (cs.isEmpty()) null else t to cs
        }

    /** Plays the clip once, from its start, so the sound settings can be heard in place. */
    fun previewSound() {
        val c = soundClipId?.let(::locate)?.clip ?: return
        // "Hear clip" is always the clip alone, whatever the switch says; the transport plays as the switch says.
        hearingClip = true
        seek(c.startUs)
        togglePlay()
        stopAtUs = c.endUs
    }

    fun closeSound(keep: Boolean) {
        val before = soundBefore
        pause()
        soundClipId = null
        soundBefore = null
        if (before == null) return
        if (!keep) apply(before, save = true)
        else if (before != tracks) {
            pushUndo(before)
            apply(tracks)
        }
    }

    /**
     * Extract sound: the clip's sound gets a copy of its own, a clip of the same file on a new audio lane at the
     * same time. The video keeps its sound; mute it on its Sound page if only the extracted copy should be heard.
     */
    fun extractSound() {
        val l = selectedClipId?.let(::locate) ?: return
        val a = assets[l.clip.assetId] ?: return
        if (!a.hasAudio || a.isAudio || l.trackId in lockedTracks) return
        val copy = l.clip.copy(id = nextClipId++, transition = null, animIn = null, animOut = null, tf = Tf())
        val list = tracks.toMutableList()
        list.add(0, Track(nextTrackId++, false, listOf(copy), nextName(false)))
        commit(list)
        selectedClipId = copy.id
        confirmTick++
    }

    /**
     * Detach audio: the clip's sound moves to a lane of its own, at the same time, and the video clip is muted, so the
     * picture and the sound can be trimmed, faded or deleted apart. One undo step puts it back.
     */
    fun detachSound() {
        val l = selectedClipId?.let(::locate) ?: return
        val a = assets[l.clip.assetId] ?: return
        if (!a.hasAudio || a.isAudio || l.trackId in lockedTracks) return
        // The picture and its sound go into one group, so they still move together (a clip already in a group keeps it).
        val group = if (l.clip.group != 0L) l.clip.group else (tracks.flatMap { it.clips }.maxOfOrNull { it.group } ?: 0L) + 1
        // The detached sound is always heard, even if the video had been muted before.
        val copy = l.clip.copy(id = nextClipId++, transition = null, animIn = null, animOut = null, tf = Tf(), snd = l.clip.snd.copy(muted = false), group = group, masks = emptyList(), key = null)
        val list = tracks.map { t ->
            if (t.id != l.trackId) t
            else t.copy(clips = t.clips.map { x -> if (x.id == l.clip.id) x.copy(snd = x.snd.copy(muted = true), group = group) else x })
        }.toMutableList()
        list.add(0, Track(nextTrackId++, false, listOf(copy), nextName(false, list)))
        commit(list)
        selectedClipId = copy.id
        confirmTick++
    }

    // ---- the crop page -----------------------------------------------------------------

    class CropSession(val clipId: Long, val asset: MediaAsset, val before: Tf)

    var cropSession by mutableStateOf<CropSession?>(null)
        private set
    /** The placement being edited on the crop page (crop, quarter turns, mirroring). */
    var cropTf by mutableStateOf(Tf())
    /** A still of the clip at the playhead, large enough to crop against. */
    var cropFrame by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
        private set

    /** The Crop tool: opens the crop page for the selected picture, or the one on top at the playhead. */
    fun openCrop(): Boolean {
        val l = (canvasClip() ?: topVideoAt(playheadUs))?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        pause()
        selectedClipId = l.clip.id
        cropSession = CropSession(l.clip.id, a, l.clip.tf)
        cropTf = l.clip.tf
        cropFrame = null
        val atUs = l.clip.srcAt((playheadUs - l.clip.startUs).coerceIn(0L, l.clip.durationUs - 1))
        viewModelScope.launch {
            cropFrame = withContext(Dispatchers.IO) { runCatching { stillOf(a, atUs) }.getOrNull() }
        }
        return true
    }

    private fun stillOf(a: MediaAsset, atUs: Long): androidx.compose.ui.graphics.ImageBitmap? {
        val app = getApplication<Application>()
        val uri = Uri.parse(originalOf(a))
        val bmp = if (a.isImage) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            app.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1600) sample *= 2
            app.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } else {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(app, uri)
                val long = maxOf(a.width, a.height).toFloat()
                val k = minOf(1f, 1600f / long)
                r.getScaledFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST, (a.width * k).toInt(), (a.height * k).toInt())
                    ?: r.getFrameAtTime(atUs)
            } finally {
                r.release()
            }
        }
        return bmp?.asImageBitmap()
    }

    fun applyCrop() {
        val c = cropSession ?: return
        if (cropTf != c.before) commit(withClip(c.clipId) { listOf(it.copy(tf = cropTf)) })
        closeCrop()
    }

    fun closeCrop() {
        cropSession = null
        cropFrame = null
    }

    // ---- the mask page -----------------------------------------------------------------

    class MaskSession(val clipId: Long, val asset: MediaAsset, val before: List<Mask>)

    var maskSession by mutableStateOf<MaskSession?>(null)
        private set
    /** The masks being edited on the page; they go onto the clip when Done is tapped. */
    var maskDraft by mutableStateOf<List<Mask>>(emptyList())
        private set
    /** The mask chosen (-1: none), and whether points of a free shape are being placed. */
    var maskSel by mutableStateOf(-1)
        private set
    var maskPen by mutableStateOf(false)
        private set
    /** The point of a free shape last touched (-1: none): the one Delete point takes away. */
    var maskPoint by mutableStateOf(-1)
    /** A still of the clip at the playhead to place the masks against. */
    var maskFrame by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
        private set

    /** The clip's masks as the preview draws them (null: none on). */
    fun maskFor(c: Clip?): MaskRun? {
        if (c == null || c.masks.isEmpty()) return null
        val a = assets[c.assetId] ?: return null
        return MaskCache.get(c.masks, a.width.toFloat() / a.height.coerceAtLeast(1))
    }

    /** The Mask tool: opens the mask page for the selected picture, or the one on top at the playhead. */
    fun openMask(): Boolean {
        val l = (canvasClip() ?: topVideoAt(playheadUs))?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        pause()
        selectedClipId = l.clip.id
        maskSession = MaskSession(l.clip.id, a, l.clip.masks)
        maskDraft = l.clip.masks
        maskSel = if (l.clip.masks.isEmpty()) -1 else 0
        maskPen = false
        maskPoint = -1
        maskFrame = null
        val atUs = l.clip.srcAt((playheadUs - l.clip.startUs).coerceIn(0L, l.clip.durationUs - 1))
        viewModelScope.launch {
            maskFrame = withContext(Dispatchers.IO) { runCatching { stillOf(a, atUs) }.getOrNull() }
        }
        return true
    }

    fun selectMask(i: Int) {
        val target = maskDraft.getOrNull(i)?.id
        if (i != maskSel) {
            dropUnfinishedMask()
            maskPen = false
            maskPoint = -1
        }
        // By its number, as taking away an unfinished shape moves the others up.
        maskSel = if (target == null) -1 else maskDraft.indexOfFirst { it.id == target }
    }

    fun maskAdd(kind: Int) {
        if (maskDraft.size >= Mask.MAX_MASKS) { tell("Up to ${Mask.MAX_MASKS} masks on a clip"); return }
        dropUnfinishedMask()
        val id = (maskDraft.maxOfOrNull { it.id } ?: 0L) + 1
        maskDraft = maskDraft + Mask(id, kind)
        maskSel = maskDraft.lastIndex
        maskPen = kind == Mask.PATH
        maskPoint = -1
    }

    fun maskEdit(i: Int, f: (Mask) -> Mask) {
        if (i !in maskDraft.indices) return
        maskDraft = maskDraft.mapIndexed { j, m -> if (j == i) f(m) else m }
    }

    fun maskDelete(i: Int) {
        if (i !in maskDraft.indices) return
        maskDraft = maskDraft.filterIndexed { j, _ -> j != i }
        maskSel = if (maskDraft.isEmpty()) -1 else i.coerceAtMost(maskDraft.lastIndex)
        maskPen = false
        maskPoint = -1
    }

    fun maskDuplicate(i: Int) {
        val m = maskDraft.getOrNull(i) ?: return
        if (maskDraft.size >= Mask.MAX_MASKS) { tell("Up to ${Mask.MAX_MASKS} masks on a clip"); return }
        val id = (maskDraft.maxOfOrNull { it.id } ?: 0L) + 1
        // A little to one side, so the copy can be seen.
        val copy = m.copy(id = id, cx = m.cx + 0.04f, cy = m.cy + 0.04f, pts = m.pts.mapIndexed { k, v -> v + 0.04f })
        maskDraft = maskDraft.take(i + 1) + copy + maskDraft.drop(i + 1)
        maskSel = i + 1
        maskPen = false
        maskPoint = -1
    }

    fun maskClear() {
        maskDraft = emptyList()
        maskSel = -1
        maskPen = false
        maskPoint = -1
    }

    fun maskStartPen() {
        if (maskDraft.getOrNull(maskSel)?.kind == Mask.PATH) maskPen = true
    }

    fun maskEndPen() {
        maskPen = false
        dropUnfinishedMask()
    }

    /** A free shape with fewer than three points is no shape: it is taken away. */
    private fun dropUnfinishedMask() {
        val i = maskSel
        val m = maskDraft.getOrNull(i) ?: return
        if (m.kind == Mask.PATH && m.pts.size < 6) {
            maskDraft = maskDraft.filterIndexed { j, _ -> j != i }
            maskSel = if (maskDraft.isEmpty()) -1 else i.coerceAtMost(maskDraft.lastIndex)
        }
    }

    fun maskDropPoint() {
        val i = maskSel
        val m = maskDraft.getOrNull(i) ?: return
        if (m.kind != Mask.PATH || m.pts.size <= 6) { tell("A shape needs at least 3 points"); return }
        val n = m.pts.size / 2
        val p = if (maskPoint in 0 until n) maskPoint else n - 1
        maskEdit(i) { it.copy(pts = it.pts.filterIndexed { k, _ -> k / 2 != p }) }
        maskPoint = -1
    }

    fun applyMask() {
        val s = maskSession ?: return
        dropUnfinishedMask()
        val keep = maskDraft.filter { it.kind != Mask.PATH || it.pts.size >= 6 }
        if (keep != s.before) commit(withClip(s.clipId) { listOf(it.copy(masks = keep)) })
        closeMask()
    }

    fun closeMask() {
        maskSession = null
        maskFrame = null
        maskDraft = emptyList()
        maskSel = -1
        maskPen = false
        maskPoint = -1
    }

    // ---- stabilisation ---------------------------------------------------------------

    /** The clip open on the Stabilize page (null: closed). */
    var stabClipId by mutableStateOf<Long?>(null)
        private set
    val stabOpen: Boolean get() = stabClipId != null
    /** Shows the clip as shot, to compare. */
    var stabCompare by mutableStateOf(false)
    /** Per clip being measured: how far along, 0..1. */
    var stabProgress by mutableStateOf<Map<Long, Float>>(emptyMap())
        private set
    private val stabJobs = HashMap<Long, java.util.concurrent.atomic.AtomicBoolean>()

    /** A clip's stabilisation ready to draw, and what it was made from (so a change makes it again). */
    class StabEntry(val sig: List<Any?>, val track: StabTrack?, val analysed: Boolean)
    var stabTracks by mutableStateOf<Map<Long, StabEntry>>(emptyMap())
        private set
    private val stabBusy = HashSet<Long>()
    private val stabAgain = HashSet<Long>()
    private val stabExec = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private fun stabSig(c: Clip) = listOf(c.assetId, c.inUs, c.outUs, c.stab, stabProgress.containsKey(c.id))

    /** The stabilisation [c] is drawn with in the preview right now, if any. Asks for it to be made when it is out of date. */
    fun stabFor(c: Clip?): StabTrack? {
        val s = c?.stab ?: return null
        if (!s.on || (stabCompare && c.id == stabClipId)) return null
        return stabTrackOf(c)
    }

    /** [c]'s stabilisation track whether it is shown or not (for the page's graph); made when out of date. */
    fun stabTrackOf(c: Clip): StabTrack? {
        if (c.stab == null) return null
        val e = stabTracks[c.id]
        if (e == null || e.sig != stabSig(c)) makeStab(c)
        // While it is made again, the last one is kept, so a slider drag never flickers.
        return e?.track
    }

    /** Whether [c] has been measured (its motion is known), from the last time its stabilisation was made. */
    fun stabAnalysed(c: Clip): Boolean? = stabTracks[c.id]?.analysed

    private fun makeStab(c: Clip) {
        if (c.id in stabBusy) { stabAgain += c.id; return }
        val a = assets[c.assetId] ?: return
        val app = getApplication<Application>()
        stabBusy += c.id
        val sig = stabSig(c)
        viewModelScope.launch {
            val e = withContext(stabExec) {
                val t = Stabilizer.track(app, a, c.inUs, c.outUs, c.stab ?: Stab())
                StabEntry(sig, t, t != null)
            }
            stabBusy -= c.id
            stabTracks = stabTracks + (c.id to e)
            // A measurement that is not there yet is not started on its own: the page asks for Analyse.
            if (stabAgain.remove(c.id)) locate(c.id)?.clip?.let { makeStab(it) }
        }
    }

    /** The file time of [c]'s frame at the playhead (for pictures that are not playing). */
    fun stabStillUs(c: Clip?): Long? = c?.srcAt((playheadUs - c.startUs).coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))

    /** The clip on the Stabilize page. */
    val stabTarget: Located? get() = stabClipId?.let(::locate)


    // ---- key & mask ------------------------------------------------------------------

    /** The clip open on the Key & Mask page (null: closed). */
    var keyClipId by mutableStateOf<Long?>(null)
        private set
    val keyOpen: Boolean get() = keyClipId != null
    val keyTarget: Located? get() = keyClipId?.let(::locate)
    /** 0 Key (colour screen), 1 Shapes, 2 Magic mask. */
    var keyTool by mutableStateOf(0)
    /** The shape being edited on the canvas. */
    var keyShape by mutableStateOf(0)
    /** How the result is seen: 0 normal, 1 matte, 2 on a chequerboard, 3 removed part in red. */
    var keyView by mutableStateOf(0)
    /** Magic mask taps choose a person (true) or take one out (false). */
    var keyTapAdd by mutableStateOf(true)
    /** On a pen shape, taps on the picture add corners. */
    var keyAddPoints by mutableStateOf(false)
    /** True while the eyedropper is waiting for a tap on the picture. */
    var keyPickArmed by mutableStateOf(false)
    private var keyPicking by mutableStateOf(false)
    /** Magic mask work: 0..1 while the AI or the selection runs (null: idle), what it is doing, and what it found or hit. */
    var matteProgress by mutableStateOf<Float?>(null)
        private set
    var matteBusy by mutableStateOf("")
        private set
    var matteNote by mutableStateOf<String?>(null)
    private var matteStop: java.util.concurrent.atomic.AtomicBoolean? = null
    private var matteSerial = 0

    fun openKey(): Boolean {
        val l = (selectedClipId?.let(::locate)?.takeIf { tracks.firstOrNull { t -> t.id == it.trackId }?.pictures == true } ?: topVideoAt(playheadUs))
            ?.takeIf { it.trackId !in lockedTracks } ?: return false
        pause()
        selectedClipId = l.clip.id
        keyClipId = l.clip.id
        keyShape = 0
        matteNote = null
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs)
        return true
    }

    /** The page works on the clip under the playhead, as Color does. */
    fun keyFollow() {
        val l = gradeTarget ?: return
        if (l.clip.id == keyClipId) return
        keyClipId = l.clip.id
        selectedClipId = l.clip.id
        keyShape = 0
        matteNote = null
    }

    fun closeKey() {
        gradeEnd()
        keyClipId = null
        keyView = 0
        keyPickArmed = false
    }

    /** What the preview and export draw for [c]: null when it has no key, or while the eyedropper reads the bare picture. */
    fun keyFor(c: Clip?): KeyFx? {
        val k = c?.key ?: return null
        if (keyPicking) return null
        return if (c.id == keyClipId && keyView != 0) k.copy(view = keyView) else k
    }

    /** Live: the preview redraws straight away; [gradeStart] and [gradeEnd] around a drag make it one undo step. */
    fun setKey(update: (KeyFx) -> KeyFx) {
        val l = keyTarget ?: return
        if (l.trackId in lockedTracks) return
        val old = l.clip.key ?: KeyFx()
        val n = update(old)
        if (n == old) return
        tracks = withClip(l.clip.id) { listOf(it.copy(key = n.takeIf { k -> !k.isDefault })) }
    }

    fun setKeyOnce(update: (KeyFx) -> KeyFx) {
        gradeStart()
        setKey(update)
        gradeEnd()
    }

    /** The clip's picture shape (width over height), for placing new shapes. */
    fun keyAspect(): Float {
        val a = keyTarget?.clip?.let { assets[it.assetId] } ?: return 16f / 9f
        return if (a.height > 0) a.width.toFloat() / a.height else 16f / 9f
    }

    fun addShape(kind: Int) {
        val n = keyTarget?.clip?.key?.shapes?.size ?: 0
        if (n >= KeyFx.MAX_SHAPES) { tell("Up to ${KeyFx.MAX_SHAPES} shapes on a clip"); return }
        val asp = keyAspect()
        setKeyOnce { k -> k.copy(shapes = k.shapes + KeyFx.newShape(kind, asp)) }
        keyShape = n
    }

    /** Puts a ready-made shape (a corner list, see ShapeLib) on the clip as a pen shape. */
    fun addShapePoints(points: List<Float>) {
        val n = keyTarget?.clip?.key?.shapes?.size ?: 0
        if (n >= KeyFx.MAX_SHAPES) { tell("Up to ${KeyFx.MAX_SHAPES} shapes on a clip"); return }
        val asp = keyAspect()
        setKeyOnce { k -> k.copy(shapes = k.shapes + KeyFx.newShape(MaskShape.PATH, asp).copy(points = points.take(MaskShape.MAX_POINTS * 2))) }
        keyShape = n
        keyAddPoints = false
    }

    fun removeShape(i: Int) {
        setKeyOnce { k -> k.copy(shapes = k.shapes.filterIndexed { j, _ -> j != i }) }
        keyShape = (keyShape - 1).coerceAtLeast(0)
    }

    fun setShape(i: Int, update: (MaskShape) -> MaskShape) {
        setKey { k -> if (i !in k.shapes.indices) k else k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) update(s) else s }) }
    }

    /** Eyedropper: the colour at ([x], [y]) of the picture becomes the colour screen. */
    fun pickKey(x: Float, y: Float) {
        keyPickArmed = false
        if (keyTarget == null) return
        keyPicking = true   // the preview shows the picture without the key, so there is a colour to read
        viewModelScope.launch {
            kotlinx.coroutines.delay(400)
            val rgb = scopes.sample(x, y)
            keyPicking = false
            if (rgb == null) { tell("Couldn't read that spot"); return@launch }
            fun b(v: Float) = (v * 255f + .5f).toInt().coerceIn(0, 255)
            val col = (0xFF shl 24) or (b(rgb[0]) shl 16) or (b(rgb[1]) shl 8) or b(rgb[2])
            setKeyOnce { k -> k.copy(chroma = k.chroma.copy(on = true, colour = col)) }
        }
    }

    /** Which long edge the AI works at, by the magic mask's quality: Faster, Better, Enhanced. */
    private fun matteEdge(q: Int) = when (q) { 0 -> 960; 2 -> 1920; else -> 1280 }

    val matteReady: Boolean get() = keyTarget?.clip?.key?.magic?.let { it.fromUs < it.toUs && MatteStore.exists(MatteStore.idFor(keyClipId ?: -1L, "raw")) } == true

    /** Runs the AI over the clip's playing part, once; then chooses the people tapped (or everyone) from the result. */
    fun analyseMatte(quality: Int) {
        val l = keyTarget ?: return
        val a = assets[l.clip.assetId] ?: return
        if (a.isImage) { tell("Magic mask works on video clips"); return }
        if (matteProgress != null) return
        val clipId = l.clip.id
        val from = l.clip.inUs; val to = l.clip.outUs
        val rawId = MatteStore.idFor(clipId, "raw")
        val stop = java.util.concurrent.atomic.AtomicBoolean(false); matteStop = stop
        matteNote = null; matteProgress = 0f; matteBusy = "Finding people"
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.Default) {
            val failure = runCatching {
                val target = MatteStore.file(rawId) ?: throw java.io.IOException("No place to keep the matte")
                com.graden.editor.cinema.AiEngine.onNpu = false
                com.graden.editor.cinema.MatteRun.run(app, android.net.Uri.parse(a.uri), from, to, matteEdge(quality), target, stop) { p ->
                    main.post { matteProgress = p; matteBusy = "Finding people" }
                }
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                if (failure != null) {
                    matteProgress = null
                    if (!stop.get()) matteNote = failure.message ?: "Couldn't make the matte"
                    android.util.Log.w("MagicMask", "analysis", failure)
                } else {
                    val cur = locate(clipId)?.clip?.key ?: KeyFx()
                    tracks = withClip(clipId) { listOf(it.copy(key = cur.copy(magic = cur.magic.copy(on = true, fromUs = from, toUs = to, quality = quality)))) }
                    matteProgress = null
                    reselectMatte(clipId)
                }
            }
        }
    }

    /** Chooses the people from the raw matte again: quick, nothing is run on the AI. */
    fun reselectMatte(forClip: Long? = null) {
        val clipId = forClip ?: keyClipId ?: return
        val mg = locate(clipId)?.clip?.key?.magic ?: return
        val raw = MatteStore.reader(MatteStore.idFor(clipId, "raw")) ?: return
        val id = MatteStore.idFor(clipId, "sel${++matteSerial}")
        val old = mg.id
        val stop = java.util.concurrent.atomic.AtomicBoolean(false); matteStop?.set(true); matteStop = stop
        matteProgress = 0f; matteBusy = "Choosing"
        val taps = mg.seeds.map { PersonSelect.Tap(raw.nearest(it.us), it.x, it.y, it.add) }
        val consistency = mg.consistency
        viewModelScope.launch(Dispatchers.Default) {
            var report: PersonSelect.Report? = null
            val failure = runCatching {
                val target = MatteStore.file(id) ?: throw java.io.IOException("No place to keep the matte")
                val w = MatteWriter(target, raw.width, raw.height)
                try {
                    report = PersonSelect(raw.width, raw.height).run(raw.count, { raw.frame(it) }, taps, consistency, { stop.get() },
                        { p -> main.post { matteProgress = p } }) { i, alpha -> w.add(raw.times[i], alpha) }
                    if (stop.get()) { w.abort(); return@runCatching }
                    w.finish()
                } catch (e: Throwable) { w.abort(); throw e }
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                matteProgress = null
                if (stop.get()) { MatteStore.delete(id); return@withContext }
                if (failure != null) { matteNote = failure.message ?: "Couldn't choose"; return@withContext }
                val cur = locate(clipId)?.clip?.key ?: return@withContext
                tracks = withClip(clipId) { listOf(it.copy(key = cur.copy(magic = cur.magic.copy(on = true, id = id)))) }
                if (old.isNotEmpty() && old != id) MatteStore.delete(old)
                matteNote = report?.let { r ->
                    buildList {
                        if (r.missed > 0) add("Nobody found under ${r.missed} tap(s): tap on a person.")
                        if (r.lost.isNotEmpty()) add("Lost the person on ${r.lost.size} frame(s); tap them where they come back.")
                        if (r.touching.isNotEmpty()) add("Touches someone else on ${r.touching.size} frame(s); a tap beside them there will separate them.")
                    }.joinToString(" ").ifEmpty { null }
                }
                saveSoon()
            }
        }
    }

    /** A tap on the picture at the playhead: choose the person there ([add]), or take them out. */
    fun matteTap(x: Float, y: Float, add: Boolean) {
        val c = keyTarget?.clip ?: return
        val us = stabStillUs(c) ?: c.inUs
        gradeStart()
        setKey { k -> k.copy(magic = k.magic.copy(seeds = k.magic.seeds + Seed(us, x, y, add))) }
        gradeEnd()
        if (matteReady) reselectMatte()
    }

    fun matteUndoTap() {
        val c = keyTarget?.clip ?: return
        if (c.key?.magic?.seeds.isNullOrEmpty()) return
        setKeyOnce { k -> k.copy(magic = k.magic.copy(seeds = k.magic.seeds.dropLast(1))) }
        if (matteReady) reselectMatte()
    }

    fun matteClearTaps() {
        setKeyOnce { k -> k.copy(magic = k.magic.copy(seeds = emptyList())) }
        if (matteReady) reselectMatte()
    }

    fun matteRemove() {
        val id = keyClipId ?: return
        cancelMatte()
        val mg = keyTarget?.clip?.key?.magic
        setKeyOnce { k -> k.copy(magic = MagicMask()) }
        if (mg != null && mg.id.isNotEmpty()) MatteStore.delete(mg.id)
        MatteStore.delete(MatteStore.idFor(id, "raw"))
        matteNote = null
    }

    fun cancelMatte() { matteStop?.set(true); matteProgress = null }

    /** Follows shape [i] of the open clip through the clip, forwards and backwards from the playhead, and keys it to match. */
    fun trackShape(i: Int) {
        val l = keyTarget ?: return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (a.isImage) { tell("Tracking needs a video clip"); return }
        if (matteProgress != null) return
        val shape = c.key?.shapes?.getOrNull(i) ?: return
        val clipId = c.id
        val aspect = keyAspect()
        val us0 = stabStillUs(c) ?: c.inUs
        val start = shape.at(us0, aspect)
        val from = c.inUs; val to = c.outUs
        val stop = java.util.concurrent.atomic.AtomicBoolean(false); matteStop = stop
        matteNote = null; matteProgress = 0f; matteBusy = "Reading frames"
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.Default) {
            var lostCount = 0
            var made: List<ShapeKey>? = null
            val failure = runCatching {
                // Small pictures kept in memory: the longer the clip, the smaller.
                val frames = ((to - from) / 1_000_000.0 * 30.0).coerceAtLeast(1.0)
                val edge = intArrayOf(480, 384, 320, 256, 192).firstOrNull { frames * it * it * 0.5625 <= 6.0e7 } ?: 160
                val grays = ArrayList<ByteArray>()
                val times = ArrayList<Long>()
                var fw = 0; var fh = 0
                com.graden.editor.cinema.FrameRun.run(app, android.net.Uri.parse(a.uri), from, to, edge, stop,
                    { us, bmp ->
                        if (fw == 0) { fw = bmp.width; fh = bmp.height }
                        if (bmp.width == fw && bmp.height == fh) {
                            val px = IntArray(fw * fh)
                            bmp.getPixels(px, 0, fw, 0, 0, fw, fh)
                            val g = ByteArray(fw * fh)
                            for (k in px.indices) { val p = px[k]; g[k] = ((((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8).toByte() }
                            grays += g; times += us
                        }
                    }, { p -> main.post { matteProgress = p * 0.5f } })
                if (stop.get()) return@runCatching
                main.post { matteBusy = "Following the shape" }
                // The frame nearest the playhead.
                var s0 = 0
                for (k in times.indices) if (abs(times[k] - us0) < abs(times[s0] - us0)) s0 = k
                val asp = fw.toFloat() / fh
                val isPath = start.kind == MaskShape.PATH
                var ccx = start.cx; var ccy = start.cy
                if (isPath && start.corners > 0) {
                    ccx = 0f; ccy = 0f
                    for (k in 0 until start.corners) { ccx += start.points[k * 2]; ccy += start.points[k * 2 + 1] }
                    ccx /= start.corners; ccy /= start.corners
                }
                val rad = (start.angle * Math.PI / 180.0).toFloat()
                val co = kotlin.math.cos(rad); val si = kotlin.math.sin(rad)
                val inside = { px: Float, py: Float ->
                    val nx = px / fw; val ny = py / fh
                    if (isPath) {
                        var inP = false
                        var j = start.corners - 1
                        for (k in 0 until start.corners) {
                            val xi = start.points[k * 2]; val yi = start.points[k * 2 + 1]
                            val xj = start.points[j * 2]; val yj = start.points[j * 2 + 1]
                            if ((yi > ny) != (yj > ny) && nx < (xj - xi) * (ny - yi) / (yj - yi + 1e-9f) + xi) inP = !inP
                            j = k
                        }
                        inP
                    } else {
                        val dx = (nx - start.cx) * asp; val dy = ny - start.cy
                        val u = dx * co + dy * si; val v = -dx * si + dy * co
                        if (start.kind == MaskShape.ELLIPSE) (u / (start.rx * 0.95f)).let { it * it } + (v / (start.ry * 0.95f)).let { it * it } <= 1f
                        else abs(u) <= start.rx * 0.95f && abs(v) <= start.ry * 0.95f
                    }
                }
                fun key(us: Long, p: ShapeTracker.P) = ShapeKey(us, p.tx / fw, p.ty / fh, p.scale, p.turnDeg)
                val out = arrayOfNulls<ShapeKey>(times.size)
                out[s0] = ShapeKey(times[s0])
                fun walk(range: IntProgression, base: Float) {
                    val tr = ShapeTracker(fw, fh)
                    if (!tr.start(grays[s0], ccx * fw, ccy * fh, inside)) throw java.io.IOException("Nothing to hold on to in that shape: pick a part of the picture with detail")
                    var done = 0
                    for (k in range) {
                        if (k == s0) continue
                        if (stop.get()) return
                        val st = tr.next(grays[k])
                        if (st.lost) lostCount++
                        out[k] = key(times[k], st.pose)
                        done++
                        if (done % 8 == 0) main.post { matteProgress = base + 0.25f * done / times.size }
                    }
                }
                walk(s0 + 1 until times.size, 0.5f)
                walk(s0 - 1 downTo 0, 0.75f)
                if (stop.get()) return@runCatching
                var ks = out.filterNotNull().sortedBy { it.us }
                if (ks.size > 1500) ks = ks.filterIndexed { k, _ -> k % 2 == 0 || k == ks.size - 1 }
                made = ks
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                matteProgress = null
                if (stop.get()) return@withContext
                if (failure != null) { matteNote = failure.message ?: "Couldn't follow the shape"; android.util.Log.w("ShapeTrack", "failed", failure); return@withContext }
                val ks = made ?: return@withContext
                if (locate(clipId) == null) return@withContext
                setKeyOnce { k -> k.copy(shapes = k.shapes.mapIndexed { j, s -> if (j == i) start.copy(keys = ks, tracked = true) else s }) }
                matteNote = if (lostCount > 0) "Followed ${ks.size} frames. Lost it on $lostCount: drag the shape to put it back there." else "Followed ${ks.size} frames."
            }
        }
    }


    // ---- cinema ----------------------------------------------------------------------

    var cinemaClipId by mutableStateOf<Long?>(null)
        private set
    val cinemaOpen: Boolean get() = cinemaClipId != null
    val cinemaTarget: Located? get() = cinemaClipId?.let(::locate)
    /** Setup or analysis running: 0..1 (null: idle), what it is, and what went wrong last. */
    var cinemaProgress by mutableStateOf<Float?>(null)
        private set
    var cinemaBusy by mutableStateOf("")
        private set
    var cinemaError by mutableStateOf<String?>(null)
    var cinemaInstalled by mutableStateOf(false)
        private set
    /** The analysis size: the long edge the picture is measured at. Bigger is finer and slower. */
    var cinemaEdge by mutableStateOf(1280)
    /** How many frames a second are analysed (12, 20 or 60); the frames between follow the nearest one. */
    var cinemaFps by mutableStateOf(12)
    private var cinemaServiceOn = false
    var cinemaView by mutableStateOf(0)
    /** What the AI runs on here: the NPU when this phone supports it, else the CPU; corrected by what really ran. */
    var cinemaEngine by mutableStateOf(if (CinemaModels.hexagon != null) "NPU" else "CPU")
        private set
    /** A foldable's fold, as Android reports it (null on other phones): for the tabletop layout. */
    var fold by mutableStateOf<Fold?>(null)
    /** Where a tap landed, until focus has been worked out for it. */
    var cinemaPending by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)
        private set
    private val cinemaRuns = mutableStateMapOf<Long, CinemaRun>()
    private var cinemaStop: java.util.concurrent.atomic.AtomicBoolean? = null
    private var cinemaResolve: kotlinx.coroutines.Job? = null

    fun openCinema(): Boolean {
        val l = (selectedClipId?.let(::locate)?.takeIf { tracks.firstOrNull { t -> t.id == it.trackId }?.pictures == true } ?: topVideoAt(playheadUs))
            ?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage) { tell("Cinema works on video clips"); return false }
        pause()
        selectedClipId = l.clip.id
        cinemaClipId = l.clip.id
        cinemaError = null
        cinemaInstalled = CinemaModels.installed(getApplication())
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs)
        if (cinemaFor(l.clip) == null) resolveCinema(l.clip)
        return true
    }

    /** The page works on the clip under the playhead, as Color does. */
    fun cinemaFollow() {
        val l = gradeTarget ?: return
        if (l.clip.id == cinemaClipId) return
        val a = assets[l.clip.assetId] ?: return
        if (a.isImage) return
        cinemaClipId = l.clip.id
        selectedClipId = l.clip.id
        if (cinemaRuns[l.clip.id] == null) resolveCinema(l.clip)
    }

    fun closeCinema() {
        gradeEnd()
        cinemaClipId = null
        showCinemaView(0)
    }

    fun showCinemaView(v: Int) { cinemaView = v; CinemaGl.view = v; CinemaGl.redraw?.invoke() }

    /** What the preview and overlay draw from for [c]: null when Cinema is off or the file isn't measured. */
    fun cinemaFor(c: Clip?): CinemaRun? = if (c?.cinema?.on == true) cinemaRuns[c.id] else null

    /** The run of the clip open on the page, on or not. */
    val cinemaRun: CinemaRun? get() = cinemaClipId?.let { cinemaRuns[it] }

    fun cinemaUs(c: Clip): Long = stabStillUs(c) ?: c.inUs

    fun setCinema(update: (Cinema) -> Cinema) {
        val l = cinemaTarget ?: run { cinemaPending = null; return }
        if (l.trackId in lockedTracks) { cinemaPending = null; return }
        val n = update(l.clip.cinema ?: Cinema())
        if (n == l.clip.cinema) { cinemaPending = null; return }
        tracks = withClip(l.clip.id) { listOf(it.copy(cinema = n)) }
        resolveCinema(locate(l.clip.id)?.clip ?: return)
    }

    fun setCinemaOnce(update: (Cinema) -> Cinema) {
        gradeStart()
        setCinema(update)
        gradeEnd()
    }

    /** Applies the clip's lens and focus to its analysis. Cheap: nothing is measured again. */
    private fun resolveCinema(c: Clip) {
        val a = assets[c.assetId] ?: return
        val ci = c.cinema ?: Cinema()
        cinemaResolve?.cancel()
        cinemaResolve = viewModelScope.launch {
            kotlinx.coroutines.delay(60)
            val run = withContext(Dispatchers.Default) { runCatching { CinemaRun.build(getApplication(), a.uri, ci) }.getOrNull() }
            // Whatever came of it, the "Focusing" tag goes: it stayed up for good when a rebuild failed.
            cinemaPending = null
            if (run != null) {
                cinemaRuns[c.id] = run
                // A measured file: the lens is ready to use on this clip.
                if (locate(c.id)?.clip?.cinema == null) tracks = withClip(c.id) { listOf(it.copy(cinema = Cinema())) }
            }
        }
    }

    /** Sets up the engine if needed, then measures the open clip's file, once. */
    fun analyseCinema(forLens: Long? = null) {
        val l = (if (forLens != null) locate(forLens) else cinemaTarget) ?: return
        val a = assets[l.clip.assetId] ?: return
        if (cinemaProgress != null) return
        val stop = java.util.concurrent.atomic.AtomicBoolean(false); cinemaStop = stop
        cinemaError = null; cinemaProgress = 0f
        val app = getApplication<Application>()
        val edge = cinemaEdge
        val fps = cinemaFps
        // Analysis goes on with the screen off or another app in front: a service with a notification holds the process.
        cinemaServiceOn = true
        ProxyJob.title = "Cinema analysis"; ProxyJob.name = a.name; ProxyJob.percent = 0
        ProxyJob.beat = android.os.SystemClock.elapsedRealtime()
        ProxyService.start(app)
        viewModelScope.launch(Dispatchers.Default) {
            val failure = runCatching {
                if (!CinemaModels.installed(app)) {
                    cinemaUi { cinemaBusy = "Setting up Cinema (${CinemaModels.downloadMb} MB, once)" }
                    CinemaModels.install(app, { p -> ProxyJob.beat = android.os.SystemClock.elapsedRealtime(); cinemaUi { cinemaProgress = p } }, { stop.get() }).getOrThrow()
                }
                cinemaUi { cinemaInstalled = true; cinemaBusy = "Analysing"; cinemaProgress = 0f }
                val s = com.graden.editor.cinema.Settings().also { it.analysisEdge = edge; it.analysisFps = fps; it.quick = forLens != null }
                com.graden.editor.cinema.AiEngine.onNpu = false
                com.graden.editor.cinema.ClipAnalyzer.run(app, android.net.Uri.parse(a.uri), s, stop) { p, m ->
                    ProxyJob.percent = p; ProxyJob.beat = android.os.SystemClock.elapsedRealtime()
                    cinemaUi { cinemaProgress = p / 100f; cinemaBusy = m; cinemaEngine = if (com.graden.editor.cinema.AiEngine.onNpu) "NPU" else "CPU" }
                }
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                cinemaServiceOn = false
                if (jobAssetId == -1) ProxyService.stop(app)
                cinemaProgress = null
                if (failure != null) { if (!stop.get()) cinemaError = failure.message ?: "Couldn't analyse this clip"; android.util.Log.w("Cinema", "analysis", failure) }
                else if (forLens != null) { LensScan.clear(); say("Scan done") }
                else locate(l.clip.id)?.clip?.let { c ->
                    if (c.cinema == null) tracks = withClip(c.id) { listOf(it.copy(cinema = Cinema())) }
                    resolveCinema(locate(c.id)?.clip ?: c)
                    saveSoon()
                }
            }
        }
    }
    private fun cinemaUi(f: () -> Unit) { main.post(f) }

    fun cancelCinema() { cinemaStop?.set(true) }

    /**
     * Tap on subject or place: single follows it and may let go, double holds on to it. Focus arrives at the frame tapped,
     * so the pull starts earlier by its length ([seconds], else the clip's speed); across a cut, or at the start of the clip,
     * it is instant.
     */
    fun cinemaTap(x: Float, y: Float, strong: Boolean, seconds: Float? = null, subjectId: Int? = null) {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        cinemaPending = androidx.compose.ui.geometry.Offset(x, y)
        val i = run.index(cinemaUs(c))
        var hit: com.graden.editor.cinema.FocusTrack.Subject? = null
        // A drag ends on the subject whose mark it was let go on, or on the depth right under the finger: it no longer
        // snaps to any box the finger happens to be inside.
        if (seconds != null) hit = subjectId?.let { id -> run.track.candidates[i].firstOrNull { it.id == id } }
        else for (v in run.track.candidates[i]) {
            if (v.score > 1 && x >= v.left && x <= v.right && y >= v.top && y <= v.bottom && (hit == null || (v.right - v.left) * (v.bottom - v.top) < (hit.right - hit.left) * (hit.bottom - hit.top))) hit = v
        }
        viewModelScope.launch(Dispatchers.Default) {
            val d = hit?.d ?: runCatching { run.maps(i).at(x, y) }.getOrDefault(.5f)
            withContext(Dispatchers.Main) {
                setCinemaOnce { ci ->
                    val at = run.cache.times[i]
                    val j = run.index((at - ((seconds ?: ci.pull) * 1e6f).toLong()).coerceAtLeast(c.inUs))
                    val calm = j < i && run.cache.scenes[j] == run.cache.scenes[i]
                    val from = if (calm) run.cache.times[j] else at
                    val length = (at - from) / 1e6f
                    val then = if (calm) hit?.let { h -> run.track.candidates[j].firstOrNull { it.id == h.id } } else hit
                    val k = when {
                        // The subject as it was when the pull begins, so tracking takes hold of the right one.
                        then != null -> CinemaKey(from, FocusEdits.TRACK, then.x, then.y, then.d, length, strong)
                        hit != null -> CinemaKey(at, FocusEdits.TRACK, hit.x, hit.y, hit.d, 0f, strong)
                        else -> CinemaKey(from, FocusEdits.FIXED, x, y, d, length, true)
                    }
                    ci.copy(keys = (ci.keys.filter { it.us < from - 1000 || it.us > at + 1000 } + k).sortedBy { it.us })
                }
            }
        }
    }

    /** Moves the playhead to file time [us] of the open clip. */
    fun cinemaSeek(us: Long) {
        val l = cinemaTarget ?: return
        seek(l.clip.startUs + ((us - l.clip.inUs) / l.clip.speed).toLong())
    }

    /** Changes one focus point. */
    fun cinemaKey(us: Long, update: (CinemaKey) -> CinemaKey) = setCinema { c -> c.copy(keys = c.keys.map { if (it.us == us) update(it) else it }) }

    /**
     * Moves a focus point in time and sets its length, kept clear of its neighbours. A tracked subject is picked up where it
     * is at the new time, so it can't lose hold of it. Returns where the point ended up.
     */
    fun cinemaMoveKey(us: Long, to: Long, seconds: Float): Long {
        val c = cinemaTarget?.clip ?: return us
        val run = cinemaRun ?: return us
        val keys = c.cinema?.keys ?: return us
        val n = keys.indexOfFirst { it.us == us }
        if (n < 0) return us
        val k = keys[n]
        val gap = 40_000L
        val low = keys.getOrNull(n - 1)?.let { it.us + (it.seconds * 1e6f).toLong() + gap } ?: c.inUs
        val high = (keys.getOrNull(n + 1)?.us?.minus(gap) ?: c.outUs).coerceAtLeast(low)
        val length = (seconds * 1e6f).toLong().coerceIn(0L, high - low)
        val i = run.index(to.coerceIn(low, high - length))
        val time = run.cache.times[i]
        val was = run.track.candidates[run.index(us)].minByOrNull { kotlin.math.abs(it.x - k.x) + kotlin.math.abs(it.y - k.y) }
        val then = if (k.mode == FocusEdits.TRACK && was != null) run.track.candidates[i].firstOrNull { it.id == was.id } else null
        setCinema { ci -> ci.copy(keys = ci.keys.map { if (it.us != us) it else it.copy(us = time, seconds = length / 1e6f, x = then?.x ?: it.x, y = then?.y ?: it.y, depth = then?.d ?: it.depth) }) }
        return time
    }

    /** Takes out one focus point, or all of them when [us] is null. */
    fun cinemaDropKey(us: Long?) = setCinemaOnce { c -> c.copy(keys = if (us == null) emptyList() else c.keys.filter { it.us != us }) }

    /** A focus point here that hands back to automatic focus. */
    fun cinemaAutoHere() {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        val time = run.cache.times[run.index(cinemaUs(c))]
        setCinemaOnce { ci -> ci.copy(keys = (ci.keys.filter { kotlin.math.abs(it.us - time) > 1000 } + CinemaKey(time, FocusEdits.AUTO, .5f, .5f, .5f, ci.pull, false)).sortedBy { it.us }) }
    }

    /** Holds focus at a depth from here on. */
    fun cinemaFixHere(depth: Float) {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        val time = run.cache.times[run.index(cinemaUs(c))]
        setCinema { ci -> ci.copy(keys = (ci.keys.filter { kotlin.math.abs(it.us - time) > 1000 } + CinemaKey(time, FocusEdits.FIXED, .5f, .5f, depth, ci.pull)).sortedBy { it.us }) }
    }

    fun removeCinema() { setCinemaOnce { Cinema(on = false) }; cinemaTarget?.clip?.let { c -> tracks = withClip(c.id) { listOf(it.copy(cinema = null)) } } }

    fun openStab(): Boolean {
        val l = (selectedClipId?.let(::locate)?.takeIf { tracks.firstOrNull { t -> t.id == it.trackId }?.pictures == true } ?: topVideoAt(playheadUs))
            ?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage) { tell("A still picture has no motion to stabilise"); return false }
        pause()
        selectedClipId = l.clip.id
        stabClipId = l.clip.id
        stabCompare = false
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs)
        // Nothing starts on its own: the page offers Analyse (or, when the motion is measured already, Stabilize).
        val c = l.clip
        c.stab?.let { stabRes = it.analysisRes }
        refreshStabMeasured()
        return true
    }

    fun closeStab() {
        gradeEnd()
        stabClipId = null
        stabCompare = false
    }

    /** Measures the motion of the clip on the page (again, if [detailed] differs). Runs in the background, with progress. */
    fun analyseStab() {
        val l = stabTarget ?: return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (c.id in stabProgress) return
        val detailed = c.stab?.detailed == true
        val gyro = Stabilizer.engineOf(c.stab ?: Stab()) == Stab.GYRO
        val res = stabRes
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        stabJobs[c.id] = stop
        stabProgress = stabProgress + (c.id to 0f)
        val app = getApplication<Application>()
        // The edit proxy is quicker to read than the original and has the same frames at the same times. The visual
        // gyro reads the original: it needs the rows in the order the sensor read them, and every bit of detail.
        val path = if (gyro) a.uri else playProxies[a.id] ?: originalOf(a)
        viewModelScope.launch {
            var last = 0f
            val result = withContext(Dispatchers.Default) {
                val progress = { p: Float -> if (p - last > 0.01f) { last = p; main.post { if (c.id in stabProgress) stabProgress = stabProgress + (c.id to p) } } }
                if (gyro) Stabilizer.analyseGyro(app, path, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed, res), progress, { stop.get() }, res)
                    // A file the phone cannot read as it is: its seekable copy instead.
                    ?: originalOf(a).takeIf { it != path && !stop.get() }?.let { alt ->
                        Stabilizer.analyseGyro(app, alt, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed, res), progress, { stop.get() }, res)
                    }
                else Stabilizer.analyse(app, path, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed), progress, { stop.get() })
            }
            stabJobs.remove(c.id)
            stabProgress = stabProgress - c.id
            if (result == null) {
                if (!stop.get()) tell("Couldn't follow the motion in this clip")
                return@launch
            }
            confirmTick++
            if (stabClipId == c.id) stabMeasured = true
            val now = locate(c.id)?.clip ?: return@launch
            if (now.stab == null) {
                commit(withClip(c.id) { listOf(it.copy(stab = Stab(detailed = detailed, analysisRes = res))) })
            } else {
                if (now.stab.analysisRes != res) tracks = withClip(c.id) { listOf(it.copy(stab = it.stab?.copy(analysisRes = res))) }
                stabTracks = stabTracks - c.id
            }
            locate(c.id)?.clip?.let { makeStab(it) }
        }
    }

    /** Measures in detail when detailed analysis is asked for and only the quick measurement exists. */
    fun analyseStabIfNeeded() {
        val c = stabTarget?.clip ?: return
        val a = assets[c.assetId] ?: return
        if (c.stab?.detailed != true) { stabTracks = stabTracks - c.id; return }
        viewModelScope.launch {
            val has = withContext(stabExec) {
                if (Stabilizer.engineOf(c.stab ?: Stab()) == Stab.GYRO) Stabilizer.findGyro(getApplication(), a, c.inUs, c.outUs, true) != null
                else Stabilizer.find(getApplication(), a, c.inUs, c.outUs, true) != null
            }
            if (!has) analyseStab() else stabTracks = stabTracks - c.id
        }
    }

    fun cancelStabAnalysis() {
        val id = stabClipId ?: return
        stabJobs[id]?.set(true)
    }

    /** Live change to the stabilisation of the clip on the page; [gradeEnd] makes the drag one undo step. */
    fun setStab(update: (Stab) -> Stab) {
        val l = stabTarget ?: return
        if (l.trackId in lockedTracks) return
        val s = update(l.clip.stab ?: Stab())
        if (s == l.clip.stab) return
        tracks = withClip(l.clip.id) { listOf(it.copy(stab = s)) }
    }

    /** One change, one undo step. */
    fun setStabOnce(update: (Stab) -> Stab) {
        gradeStart()
        setStab(update)
        gradeEnd()
    }

    /** Whether the clip on the page has its motion measured already, at [stabRes] (null: not known yet). */
    var stabMeasured by mutableStateOf<Boolean?>(null)
        private set

    /** The resolution the motion is measured at, long side in px (the last one chosen; 960 to start with). */
    var stabRes by mutableStateOf(VGyro.LONG)
        private set

    fun chooseStabRes(r: Int) {
        if (r == stabRes) return
        stabRes = r
        // A stabilised clip keeps the resolution its measurement is used at.
        if (stabTarget?.clip?.stab != null) setStabOnce { it.copy(analysisRes = r) }
        refreshStabMeasured()
    }

    private fun refreshStabMeasured() {
        val l = stabTarget ?: return
        val a = assets[l.clip.assetId] ?: return
        val c = l.clip
        val r = stabRes
        stabMeasured = null
        viewModelScope.launch {
            val has = withContext(stabExec) { Stabilizer.measured(getApplication(), a, c.inUs, c.outUs, c.stab ?: Stab(), r) }
            if (stabClipId == c.id && stabRes == r) stabMeasured = has
        }
    }

    /** The page's main button: measures the motion when it is not measured yet, else stabilises with it. */
    fun analyseOrApply() {
        val c = stabTarget?.clip ?: return
        if (stabMeasured == true && c.stab == null) { setStabOnce { it.copy(analysisRes = stabRes) }; return }
        analyseStab()
    }

    /** Takes the stabilisation off the clip (its measurement is kept, so turning it back on is instant). */
    fun removeStab() {
        val l = stabTarget ?: return
        if (l.clip.stab == null) return
        commit(withClip(l.clip.id) { listOf(it.copy(stab = null)) })
        stabTracks = stabTracks - l.clip.id
        tell("Stabilization removed")
    }

    // ---- captions ---------------------------------------------------------------------

    /** A caption run in progress: what it is doing, how far (0..1), and which clip of how many. */
    class CaptionRun(val title: String, val progress: Float, val detail: String)
    var captionRun by mutableStateOf<CaptionRun?>(null)
        private set
    @Volatile private var captionStop = false
    /** The captions sheet: null closed; else for the whole project (-1) or a clip's id. */
    var captionSheetFor by mutableStateOf<Long?>(null)

    fun openCaptions(clipId: Long?) {
        captionSheetFor = clipId ?: -1L
        // The earlier speaker and sound models are replaced by better ones: free their space.
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) { CaptionModels.removeRetired(app) }
    }

    /** The clips whose sound is captioned, in timeline order: every clip with sound, on picture and sound lanes. */
    private fun soundClips(only: Long?): List<Pair<Track, Clip>> = tracks.flatMap { t ->
        if (t.captions) emptyList() else t.clips.filter { c ->
            val a = assets[c.assetId] ?: return@filter false
            (only == null || c.id == only) && (a.hasAudio || a.isAudio) && !a.isImage
        }.map { t to it }
    }.sortedBy { it.second.startUs }

    /**
     * Makes captions: for the whole project ([clipId] null) onto one new caption layer at the top, or for one clip into
     * the free space of the caption layer right above it (a new one there when that is taken). Each caption is a line
     * of dialogue or a sentence, as subtitles are cut.
     */
    fun makeCaptions(clipId: Long?, lang: String) {
        if (captionRun != null) return
        val app = getApplication<Application>()
        val sources = soundClips(clipId)
        if (sources.isEmpty()) { tell(if (clipId == null) "No clip with sound to caption" else "This clip has no sound"); return }
        captionStop = false
        captionRun = CaptionRun("Loading the speech model", 0f, "")
        viewModelScope.launch {
            val made = withContext(Dispatchers.Default) {
                // The voice finder (under 1 MB) comes with the speech models; fetched here for those downloaded before it.
                if (CaptionModels.vad(app) == null) withContext(Dispatchers.IO) { CaptionModels.download(app, CaptionModels.VAD, {}, { false }) }
                runCatching {
                    Captioner.Session(app).use { session ->
                        val all = ArrayList<Pair<Clip, Cue>>()
                        for ((i, pair) in sources.withIndex()) {
                            if (captionStop) return@runCatching null
                            val (_, c) = pair
                            val a = assets[c.assetId] ?: continue
                            main.post { captionRun = CaptionRun("Listening", i.toFloat() / sources.size, "${a.name} · ${i + 1} of ${sources.size}") }
                            val cues = session.caption(originalOf(a), c.inUs, c.outUs, lang) { p ->
                                main.post { if (captionRun != null) captionRun = CaptionRun("Writing captions", (i + p) / sources.size, "${a.name} · ${i + 1} of ${sources.size}") }
                            } ?: if (captionStop) return@runCatching null else continue
                            for (cue in cues) all += c to cue
                        }
                        all
                    }
                }
            }
            captionRun = null
            val list = made.getOrElse { tell(it.message ?: "Couldn't make captions"); return@launch } ?: run { tell("Captions stopped"); return@launch }
            // To the timeline: each caption where its words are heard (the clip's speed and trim applied).
            val timed = list.mapNotNull { (c, cue) ->
                val s = (c.startUs + (cue.startUs - c.inUs) / c.speed).toLong().coerceIn(c.startUs, c.endUs)
                val e = (c.startUs + (cue.endUs - c.inUs) / c.speed).toLong().coerceIn(c.startUs, c.endUs)
                if (e - s < MIN_CLIP_US) null else Triple(s, e, cue)
            }
            if (timed.isEmpty()) { tell("No speech or music found"); return@launch }
            placeCaptions(clipId, timed)
        }
    }

    /** The size new captions get ([Caption.SIZES], normal by default). */
    var captionSize by mutableStateOf(getApplication<Application>().getSharedPreferences("captions", 0).getInt("size", 2))
        private set

    fun chooseCaptionSize(i: Int) {
        captionSize = i.coerceIn(0, 4)
        getApplication<Application>().getSharedPreferences("captions", 0).edit().putInt("size", captionSize).apply()
    }

    /** Whether the project has captions already (so their size can be changed too). */
    val hasCaptions: Boolean get() = tracks.any { t -> t.captions && t.clips.isNotEmpty() }

    /** Every caption in the project at [captionSize] (one undo step). */
    fun applyCaptionSizeToAll() {
        if (!hasCaptions) return
        commit(tracks.map { t -> if (!t.captions || t.id in lockedTracks) t else t.copy(clips = t.clips.map { c -> c.caption?.let { cap -> c.copy(caption = cap.copy(size = captionSize)) } ?: c }) })
        tell("Captions resized")
    }

    // ---- texts (captions and titles) ------------------------------------------------------------------

    /** The text being styled in the text panel (its clip id), and which tab of it is open. */
    var textPanelFor by mutableStateOf<Long?>(null)
    var textTab by mutableIntStateOf(0)

    fun openText(clipId: Long, tab: Int = 0) { pause(); selectedClipId = clipId; textTab = tab; textPanelFor = clipId }

    /** The selected clip's text, or null. */
    fun captionOf(clipId: Long?): Caption? = clipId?.let(::locate)?.clip?.caption

    /** Starts a change to a text that may take many steps (a slider, a drag): it is one undo step, ended by [textEditEnd]. */
    fun textEditStart() = canvasEditStart()
    fun textEditEnd() = canvasEditEnd()

    /**
     * Changes the text of clip [clipId] by [f] (between [textEditStart] and [textEditEnd]: live, one undo step; else
     * one step of its own). [lane]: every text on its lane the same way (a whole set of captions).
     */
    fun styleText(clipId: Long, lane: Boolean = false, f: (Caption) -> Caption) {
        val l = locate(clipId) ?: return
        if (l.trackId in lockedTracks || l.clip.caption == null) return
        val ts = tracks.map { t ->
            if (t.id != l.trackId) t
            else t.copy(clips = t.clips.map { c -> if ((c.id == clipId || lane) && c.caption != null) c.copy(caption = f(c.caption)) else c })
        }
        if (canvasBefore != null) apply(ts) else commit(ts)
    }

    /**
     * A text's animation being shown in the preview (the clip and µs into it), without moving the playhead: picked in
     * the text panel, it plays once over the picture as it is.
     */
    var textDemo by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    private var textDemoJob: kotlinx.coroutines.Job? = null

    fun previewTextAnim(clipId: Long, out: Boolean) {
        val c = locate(clipId)?.clip ?: return
        val cap = c.caption ?: return
        val dur = c.durationUs
        val span = kotlin.math.min(if (out) cap.outUs else cap.inUs, dur / 2) + 300_000L
        val from = if (out) (dur - span).coerceAtLeast(0L) else 0L
        textDemoJob?.cancel()
        textDemoJob = viewModelScope.launch {
            val t0 = System.nanoTime()
            while (true) {
                val t = from + (System.nanoTime() - t0) / 1000L
                if (t > from + span) break
                textDemo = clipId to t.coerceAtMost(dur - 1)
                kotlinx.coroutines.delay(16)
            }
            // Holds the end for a moment, then shows the text as it is at the playhead again.
            kotlinx.coroutines.delay(250)
            textDemo = null
        }
    }

    /** How long a text added by hand lasts at first. */
    val textUs = 3_000_000L

    /** Adds [cap] as a text at the playhead: on the top text lane where it is free there, else on a new one at the top. */
    fun addText(cap: Caption) {
        val at = playheadUs
        val list = tracks.toMutableList()
        val free = list.lastOrNull { t -> t.captions && t.id !in lockedTracks && t.id !in hiddenTracks && t.clips.none { it.startUs < at + textUs && it.endUs > at } }
        val clip = Clip(nextClipId++, CAPTION_ASSET, 0L, textUs, at, caption = cap)
        if (free != null) list[list.indexOf(free)] = free.copy(clips = free.clips + clip)
        else list.add(list.indexOfLast { it.video } + 1, Track(nextTrackId++, true, listOf(clip), nextName(true, list), captions = true))
        commit(list)
        mediaBoxOpen = false
        openText(clip.id, 0)
    }

    /** A text from the media box is dragged over lane [laneKey] (null: outside the timeline), its left edge at [timeUs]. */
    fun hoverText(laneKey: Int?, timeUs: Long) {
        if (laneKey == null) { clearDrop(); return }
        val lane = tracks.firstOrNull { it.id == laneKey }
        val target = if (lane != null && lane.captions && lane.id !in lockedTracks) lane.id else NEW_VIDEO
        drop = slot(target, timeUs, textUs, null)
    }

    /** Drops the dragged text [cap] where [hoverText] showed. */
    fun dropText(cap: Caption) {
        val d = drop ?: return
        clearDrop()
        confirmTick++
        val clip = Clip(nextClipId++, CAPTION_ASSET, 0L, textUs, d.startUs, caption = cap)
        val list = pushed(tracks, d, null).toMutableList()
        val i = list.indexOfFirst { it.id == d.trackId }
        if (i >= 0) list[i] = list[i].copy(clips = list[i].clips + clip.copy(startUs = freeStart(list[i].clips, d.startUs, textUs)))
        else list.add(list.indexOfLast { it.video } + 1, Track(nextTrackId++, true, listOf(clip), nextName(true, list), captions = true))
        commit(list)
        selectedClipId = clip.id
    }

    /**
     * The text on the picture under [p] (preview pixels of a [w] × [h] canvas), the highest one first: its clip, or
     * null. For touching texts on the preview.
     */
    fun textAt(p: androidx.compose.ui.geometry.Offset, w: Float, h: Float): Clip? {
        val area = CaptionRender.videoRect(tracks, assets, hiddenTracks, playheadUs, w, h, meta.scaling == "Fill")
        for (t in tracks.asReversed()) {
            if (!t.captions || t.id in hiddenTracks) continue
            val c = t.clipAt(playheadUs) ?: continue
            val cap = c.caption ?: continue
            val b = CaptionRender.bounds(cap, area) ?: continue
            // Undo its turn, so a turned text is touched where it shows.
            val r = Math.toRadians(-cap.rot.toDouble())
            val dx = p.x - b.centerX(); val dy = p.y - b.centerY()
            val lx = (dx * kotlin.math.cos(r) - dy * kotlin.math.sin(r)).toFloat() + b.centerX()
            val ly = (dx * kotlin.math.sin(r) + dy * kotlin.math.cos(r)).toFloat() + b.centerY()
            if (b.contains(lx, ly)) return c
        }
        return null
    }

    fun cancelCaptions() { captionStop = true; Captioner.cancel() }

    /** Lays the captions on a caption layer: speech first, then lyrics, then music, each where the others leave room. */
    private fun placeCaptions(clipId: Long?, cues: List<Triple<Long, Long, Cue>>) {
        val src = clipId?.let(::locate)
        var list = tracks.toMutableList()
        // The layer: for one clip, the caption layer right above its lane where it is free over the clip; else a new one.
        val newLane = { at: Int -> Track(nextTrackId++, true, emptyList(), nextName(true, list), captions = true).also { list.add(at, it) } }
        var lane: Track = if (src != null) {
            val i = list.indexOfFirst { it.id == src.trackId }
            val next = list.getOrNull(i + 1)
            val free = next != null && next.captions && next.id !in lockedTracks && next.clips.none { it.startUs < src.clip.endUs && it.endUs > src.clip.startUs }
            if (free) next!! else newLane(i + 1)
        } else newLane(list.size)
        val placed = ArrayList(lane.clips)
        val order = cues.sortedWith(compareBy({ it.third.kind }, { it.first }))
        for ((s0, e0, cue) in order) {
            var s = s0; var e = e0
            // Around what is there already: trimmed to the free part, or left out when too little is free.
            for (o in placed) {
                if (o.startUs < e && o.endUs > s) {
                    if (o.startUs <= s) s = o.endUs else e = o.startUs
                }
            }
            if (e - s < 400_000) continue
            placed += Clip(nextClipId++, CAPTION_ASSET, 0L, e - s, s, caption = Caption(cue.text, cue.kind, if (s == s0) cue.tintFrom else -1, captionSize))
        }
        val made = placed.size - lane.clips.size
        if (made <= 0) { tell("No room for the captions"); return }
        lane = lane.copy(clips = placed.sortedBy { it.startUs })
        list = list.map { if (it.id == lane.id) lane else it }.toMutableList()
        commit(list)
        tell("$made captions on ${lane.name}")
    }

    /** Puts a subtitle file's lines (.srt, .vtt, .ass) on a new caption layer, at their own times. */
    fun importSubtitles(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val lines = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) }.let(Subtitles::parse) }.getOrDefault(emptyList())
            }
            if (lines.isEmpty()) { tell("No subtitles found in that file"); return@launch }
            placeCaptions(null, lines.map { Triple(it.startUs, it.endUs, Cue(it.startUs, it.endUs, it.text, Cue.SPEECH)) })
        }
    }

    /** Writes the texts on the timeline into [uri] as SubRip. */
    fun exportSubtitles(uri: Uri) {
        val app = getApplication<Application>()
        val text = Subtitles.srt(tracks, hiddenTracks)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }.isSuccess }
            tell(if (ok) "Subtitles saved" else "Couldn't save the subtitles")
        }
    }

    val hasTexts: Boolean get() = tracks.any { t -> t.captions && t.clips.isNotEmpty() }

    /** The caption whose words are being edited (null: none). */
    var captionEditFor by mutableStateOf<Long?>(null)

    // The models: which are here (bumped when one arrives or goes), and downloads in progress by model id (0..1).
    var modelsTick by mutableStateOf(0)
        private set
    var modelDownloads by mutableStateOf<Map<String, Float>>(emptyMap())
        private set
    /** Why a model's last download failed, by model id, in words (cleared when it is tried again). */
    var modelErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    private fun downloadError(e: Throwable, host: String): String = when (e) {
        is java.net.UnknownHostException -> "Can't reach $host. Check the connection (or its DNS), or add the file from storage."
        is java.net.SocketTimeoutException -> "The connection timed out. Try again; the download resumes where it stopped."
        is java.net.ConnectException, is java.net.NoRouteToHostException -> "No connection to $host. Try again when online."
        is javax.net.ssl.SSLException -> "The secure connection to $host failed. Try again on another network."
        else -> e.message ?: "The download failed. Try again."
    }
    private val downloadStops = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean>()

    fun downloadModel(spec: CaptionModels.Spec) {
        if (spec.id in modelDownloads) { downloadStops[spec.id]?.set(true); return }
        val app = getApplication<Application>()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        downloadStops[spec.id] = stop
        modelDownloads = modelDownloads + (spec.id to 0f)
        modelErrors = modelErrors - spec.id
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                CaptionModels.download(app, spec, { p -> main.post { if (spec.id in modelDownloads) modelDownloads = modelDownloads + (spec.id to p) } }, { stop.get() })
            }
            modelDownloads = modelDownloads - spec.id
            downloadStops.remove(spec.id)
            val speech = spec === CaptionModels.WHISPER_BEST || spec === CaptionModels.WHISPER_FAST
            if (r.isSuccess && speech) {
                CaptionModels.choose(app, spec.id)
                if (CaptionModels.vad(app) == null) withContext(Dispatchers.IO) { CaptionModels.download(app, CaptionModels.VAD, {}, { stop.get() }) }
            }
            r.onFailure { if (!stop.get()) modelErrors = modelErrors + (spec.id to downloadError(it, android.net.Uri.parse(spec.url).host ?: "the server")) }
            modelsTick++
        }
    }

    /** Adds a model from storage: a Whisper model of one's own ([target] null), or one of the listed GGUF models. */
    fun importModel(uri: android.net.Uri, target: CaptionModels.Spec?) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { CaptionModels.import(app, uri, target) }
            r.onSuccess { tell("${target?.title ?: "Your Whisper model"} is ready") }.onFailure { tell(it.message ?: "Couldn't add the model") }
            modelsTick++
        }
    }

    fun chooseWhisper(id: String) { CaptionModels.choose(getApplication(), id); modelsTick++ }

    fun deleteModel(spec: CaptionModels.Spec?) {
        val app = getApplication<Application>()
        if (spec == null) java.io.File(CaptionModels.dir(app), CaptionModels.WHISPER_OWN_FILE).delete() else CaptionModels.delete(app, spec)
        modelsTick++
    }

    /** Changes the words of caption clip [clipId]. */
    fun setCaptionText(clipId: Long, text: String) {
        val l = locate(clipId) ?: return
        if (l.clip.caption == null || l.trackId in lockedTracks) return
        // A two-speaker caption keeps its second line grey: from wherever the line break now is.
        commit(withClip(clipId) { listOf(it.copy(caption = it.caption?.let { cap ->
            cap.copy(text = text, tintFrom = if (cap.tintFrom > 0 && '\n' in text) text.indexOf('\n') + 1 else -1)
        })) })
    }

    /** What captioning would cover: the clips with sound and their total length. */
    fun captionSources(clipId: Long?): Pair<Int, Long> = soundClips(clipId).let { l -> l.size to l.sumOf { it.second.durationUs } }

    // ---- the trim page ---------------------------------------------------------------

    /**
     * A clip being trimmed on its own page.
     * (what follows moves along), and on other lanes up to the next clip.
     */
    /**
     * A clip being trimmed. [prev] and [next] are its neighbours on the same lane, shown on the trim page so
     * a gap can be seen and closed. On V0 the clips always touch (what follows moves along), so there are no
     * limits; on other lanes an edge may go up to its neighbour, or to the start of the timeline.
     */
    class TrimSession(val trackId: Int, val asset: MediaAsset, val orig: Clip, val prev: Clip?, val next: Clip?) {
        val onV0: Boolean get() = trackId == 0
    }

    var trimSession by mutableStateOf<TrimSession?>(null)
        private set
    var trimIn by mutableLongStateOf(0L)
        private set
    var trimOut by mutableLongStateOf(0L)
        private set
    /** Where the trim page's preview is, in source time. */
    var trimPos by mutableLongStateOf(0L)
        private set
    var trimPlaying by mutableStateOf(false)
        private set
    /** The speed being set on the trim page. */
    var trimSpeed by mutableFloatStateOf(1f)
        private set
    /** True when the trim page changes the clip's length by its speed rather than by cutting it. */
    var trimBySpeed by mutableStateOf(false)

    /** The speed curve being set on the trim page (see [Ramp]); empty: one speed, [trimSpeed]. */
    var trimRamp by mutableStateOf<List<Float>>(emptyList())
        private set
    /** The Speed side shows the curve editor rather than the single speed. */
    var trimCurveMode by mutableStateOf(false)

    /** The selection's length on the timeline at the speed (or curve) being set. */
    val trimLengthUs: Long get() = if (trimRamp.isEmpty()) ((trimOut - trimIn) / trimSpeed).toLong() else Ramp.table(trimRamp, (trimOut - trimIn).coerceAtLeast(1L)).last().toLong()

    /** The average speed: the single speed, or what the curve comes to over the whole clip. */
    val trimAvgSpeed: Float get() = if (trimRamp.isEmpty()) trimSpeed else ((trimOut - trimIn).toFloat() / trimLengthUs.coerceAtLeast(1L)).coerceIn(0.1f, 10f)

    /** Sets the curve (empty: back to the single speed). The clip's start stays; on a free lane its end moves. */
    fun shapeTrimRamp(r: List<Float>) {
        trimRamp = r
        if (r.isEmpty()) trimSpeed = trimSpeed.coerceIn(0.1f, 10f)
    }

    /** The speed of the clip at source time [src] on the trim page. */
    fun trimSpeedAtSrc(src: Long): Float =
        if (trimRamp.isEmpty()) trimSpeed else Ramp.speedAtSrc(trimRamp, (src - trimIn).toFloat() / (trimOut - trimIn).coerceAtLeast(1L))

    /** Timeline time inside the clip (from its start) of source time [src], with the curve. */
    fun trimLocalOf(src: Long): Long =
        if (trimRamp.isEmpty()) ((src - trimIn) / trimSpeed).toLong() else Ramp.localOf(trimRamp, (trimOut - trimIn).coerceAtLeast(1L), src - trimIn)

    /** Source time at timeline time [local] inside the clip (from its start), with the curve. */
    fun trimSrcOfLocal(local: Long): Long =
        if (trimRamp.isEmpty()) trimIn + (local * trimSpeed).toLong() else trimIn + Ramp.srcOf(trimRamp, (trimOut - trimIn).coerceAtLeast(1L), local)

    /** The clip as the trim page has it now. */
    private fun trimmedClip(t: TrimSession): Clip = t.orig.copy(
        inUs = trimIn, outUs = trimOut, speed = trimAvgSpeed, ramp = if (Ramp.isFlat(trimRamp)) emptyList() else trimRamp,
        startUs = if (t.onV0) t.orig.startUs else trimStartUs,
    )

    /** Where the clip starts on the timeline while it is being trimmed (a left edge pulled on a free lane moves it). */
    var trimStartUs by mutableLongStateOf(0L)
        private set
    val trimEndUs: Long get() = trimStartUs + trimLengthUs

    private val unlimited = Long.MAX_VALUE / 4

    /** Lengthening keeping the start has no limit: clips after it are pushed along. */
    private fun roomRight(t: TrimSession) = unlimited

    /**
     * Lengthening keeping the end (pulling the left edge on a free lane) pushes the clips before it back, as far as
     * the start of the timeline: they can be packed up against zero but no further.
     */
    private fun roomLeft(t: TrimSession): Long {
        if (t.onV0) return unlimited
        val before = tracks.first { it.id == t.trackId }.clips.filter { it.id != t.orig.id && it.endUs <= t.orig.startUs }
        return trimEndUs - before.sumOf { it.durationUs }
    }

    /**
     * The lane as it would be with the trim being made: this clip at its new place and length, and the clips either
     * side pushed out of its way (on V0 they are simply packed). Used both to draw the trim page and to apply it.
     */
    fun trimLaneNow(): List<Clip> {
        val t = trimSession ?: return emptyList()
        val me = trimmedClip(t)
        val lane = tracks.first { it.id == t.trackId }.clips.filter { it.id != me.id }
        if (t.onV0) return pack((lane.filter { it.startUs < t.orig.startUs } + me + lane.filter { it.startUs > t.orig.startUs }).sortedBy { if (it.id == me.id) t.orig.startUs else it.startUs })
        var floor = me.endUs
        val after = lane.filter { it.startUs >= t.orig.endUs }.sortedBy { it.startUs }.map { c -> c.copy(startUs = maxOf(c.startUs, floor)).also { floor = it.endUs } }
        var ceil = me.startUs
        val before = lane.filter { it.endUs <= t.orig.startUs }.sortedByDescending { it.startUs }.map { c ->
            c.copy(startUs = minOf(c.startUs, ceil - c.durationUs).coerceAtLeast(0L)).also { ceil = it.startUs }
        }
        return before.reversed() + me + after
    }

    /** True while the trim is pushing a neighbour out of its place (for the trim page's cue). */
    fun trimPushing(prev: Boolean): Boolean {
        val t = trimSession ?: return false
        val now = trimLaneNow()
        val orig = if (prev) t.prev else t.next
        val moved = orig?.let { o -> now.firstOrNull { it.id == o.id } } ?: return false
        return moved.startUs != orig.startUs
    }

    /** How long the clip may become keeping its start (for the trim page's length presets). */
    fun trimRoomRight(): Long = trimSession?.let(::roomRight) ?: unlimited

    /** Sets the speed directly (0.1× to 10×), keeping the start, within the room the clip has on its lane. */
    fun changeTrimSpeed(v: Float) {
        val t = trimSession ?: return
        val floor = (trimOut - trimIn).toFloat() / roomRight(t)
        trimRamp = emptyList()
        trimSpeed = v.coerceIn(maxOf(0.1f, floor), 10f)
    }

    /**
     * Speed side: makes the clip last [lenUs] on the timeline by changing its speed, cutting nothing. With [fromLeft]
     * (on a free lane) the end stays put and the start moves, as when its left edge is pulled.
     */
    fun setTrimLengthBySpeed(lenUs: Long, fromLeft: Boolean = false) {
        val t = trimSession ?: return
        val end = trimEndUs
        val len = lenUs.coerceIn(MIN_CLIP_US, if (fromLeft) roomLeft(t) else roomRight(t))
        if (trimRamp.isNotEmpty()) {
            // A curve keeps its shape and is scaled as a whole to the new length.
            val k = trimLengthUs.toFloat() / len
            trimRamp = Ramp.free(Ramp.points(trimRamp).map { it.first to it.second * k })
        } else trimSpeed = ((trimOut - trimIn).toFloat() / len).let {
            // Back at its own length, to within half a frame: exactly 1×, not a hair off it.
            if (abs(trimOut - trimIn - len) <= trimFrameUs() / 2) 1f else it.coerceIn(0.1f, 10f)
        }
        if (fromLeft && !t.onV0) trimStartUs = end - trimLengthUs
    }

    /** The trim page's own player: the whole source, unclipped, so frames outside the clip can be reached. */
    private val trimPlayerLazy = lazy {
        ExoPlayer.Builder(getApplication()).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying && trimPlaying && playbackState == Player.STATE_ENDED) trimPlaying = false
                }
                override fun onRenderedFirstFrame() { trimShown = true }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY && trimSeekWanted && !trimPlaying) trimSeek(trimPos, fast = true)
                }
            })
        }
    }
    val trimPlayer: ExoPlayer by trimPlayerLazy

    /** The source's frame length, for snapping and nudging. */
    fun trimFrameUs(): Long = (1_000_000f / (trimSession?.asset?.fps ?: fps).coerceAtLeast(1f)).toLong()

    /** The Trim tool: opens the trim page for the selected clip, or the one under the playhead. Pictures have nothing to trim. */
    // ---- the trim page's own undo ----
    // Steps taken on the trim page can be undone and redone there without touching anything else. When the page
    // closes with Done, all of them together become a single step of the main undo.

    private data class TrimSnap(val tracks: List<Track>, val clipId: Long, val inUs: Long, val outUs: Long, val speed: Float, val startUs: Long, val ramp: List<Float>)

    private val trimHistory = ArrayList<TrimSnap>()
    private var trimAt = 0
    var canTrimUndo by mutableStateOf(false)
        private set
    var canTrimRedo by mutableStateOf(false)
        private set

    private fun trimSnap(): TrimSnap? {
        val t = trimSession ?: return null
        return TrimSnap(tracks, t.orig.id, trimIn, trimOut, trimSpeed, trimStartUs, trimRamp)
    }

    private fun trimHistoryChanged() {
        canTrimUndo = trimAt > 0
        canTrimRedo = trimAt < trimHistory.size - 1
    }

    /** Marks the end of one change on the trim page (a drag let go, a chip pressed, a frame step). */
    fun trimMark() {
        val s = trimSnap() ?: return
        if (trimHistory.getOrNull(trimAt) == s) return
        while (trimHistory.size > trimAt + 1) trimHistory.removeAt(trimHistory.size - 1)
        trimHistory += s
        trimAt = trimHistory.size - 1
        if (trimHistory.size > 100) {
            trimHistory.removeAt(0)
            trimAt--
        }
        trimHistoryChanged()
    }

    fun trimUndo() {
        if (trimAt <= 0) return
        trimAt--
        restoreTrim(trimHistory[trimAt])
    }

    fun trimRedo() {
        if (trimAt >= trimHistory.size - 1) return
        trimAt++
        restoreTrim(trimHistory[trimAt])
    }

    private fun restoreTrim(s: TrimSnap) {
        tracks = s.tracks
        val l = locate(s.clipId) ?: return
        val a = assets[l.clip.assetId] ?: return
        selectedClipId = s.clipId
        startTrimOn(l, a)
        trimIn = s.inUs
        trimOut = s.outUs
        trimSpeed = s.speed
        trimRamp = s.ramp
        trimStartUs = s.startUs
        trimSeek(trimIn)
        trimHistoryChanged()
    }

    /** The project as it was when the trim page opened: what cancel goes back to, and the one undo step for it all. */
    private var trimBeforeAll: List<Track>? = null

    fun openTrim(bySpeed: Boolean = false): Boolean {
        trimBySpeed = bySpeed
        if (selectedClipId == null) selectAtPlayhead()
        val l = selectedClipId?.let(::locate) ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage || l.trackId in lockedTracks) return false
        pause()
        trimBeforeAll = tracks
        startTrimOn(l, a)
        // At the moment the editor was on, if that is in the clip.
        if (playheadUs > l.startUs && playheadUs < l.startUs + l.clip.durationUs) trimSeek(l.clip.srcAt(playheadUs - l.startUs).coerceIn(trimIn, trimOut - 1))
        trimHistory.clear()
        trimAt = 0
        trimSnap()?.let { trimHistory += it }
        trimHistoryChanged()
        return true
    }

    private fun startTrimOn(l: Located, a: MediaAsset) {
        val lane = tracks.first { it.id == l.trackId }.clips
        val next = lane.filter { it.startUs >= l.clip.endUs && it.id != l.clip.id }.minByOrNull { it.startUs }
        val prev = lane.filter { it.endUs <= l.clip.startUs && it.id != l.clip.id }.maxByOrNull { it.endUs }
        trimSession = TrimSession(l.trackId, a, l.clip, prev, next)
        trimStartUs = l.clip.startUs
        trimIn = l.clip.inUs
        trimOut = l.clip.outUs
        trimPos = l.clip.inUs
        trimPlaying = false
        trimSpeed = l.clip.speed
        trimRamp = l.clip.ramp
        trimCurveMode = l.clip.ramp.isNotEmpty()
        // The playback proxy is used where there is one: it seeks quickly, with the same timestamps as the original.
        val src = playProxies[a.id]?.let { Uri.fromFile(File(it)).toString() } ?: originalOf(a)
        trimShown = false
        trimPlayer.volume = 1f
        trimPlayer.setMediaItem(MediaItem.fromUri(src), trimIn / 1000L)
        trimPlayer.prepare()
    }

    /** Which clip of how many on its lane the trim page is on, for "2 / 5". */
    fun trimPlace(): Pair<Int, Int> {
        val t = trimSession ?: return 0 to 0
        val lane = tracks.first { it.id == t.trackId }.clips.sortedBy { it.startUs }
        return (lane.indexOfFirst { it.id == t.orig.id } + 1) to lane.size
    }

    /**
     * Moves the trim page to the previous or next clip on the same lane (pictures included in the order but
     * skipped, having nothing to trim). What was done to this clip is kept; it all becomes one undo step at the end.
     */
    fun trimSwitch(toNext: Boolean): Boolean {
        val t = trimSession ?: return false
        stageTrim()
        val lane = tracks.first { it.id == t.trackId }.clips.sortedBy { it.startUs }
        val here = lane.indexOfFirst { it.id == t.orig.id }
        val order = if (toNext) lane.drop(here + 1) else lane.take(here).reversed()
        val target = order.firstOrNull { assets[it.assetId]?.isImage == false } ?: run {
            // Nothing that way: stay, re-reading this clip as staged.
            locate(t.orig.id)?.let { l -> assets[l.clip.assetId]?.let { startTrimOn(l, it) } }
            return false
        }
        val a = assets[target.assetId] ?: return false
        selectedClipId = target.id
        startTrimOn(Located(t.trackId, target, target.startUs), a)
        trimMark()
        return true
    }

    /** Moves the trim page to clip [id], on any lane (a tap on it), its playhead at timeline time [atUs]. */
    fun trimSwitchTo(id: Long, atUs: Long? = null): Boolean {
        val t = trimSession ?: return false
        if (id == t.orig.id || !canTrim(id)) return false
        stageTrim()
        val l = locate(id) ?: return false
        val a = assets[l.clip.assetId] ?: return false
        selectedClipId = id
        startTrimOn(l, a)
        if (atUs != null) trimSeek(l.clip.srcAt((atUs - l.startUs).coerceIn(0L, l.clip.durationUs)).coerceIn(trimIn, trimOut - 1))
        trimMark()
        return true
    }

    /** True for a clip with something to trim (not a picture or a text), on a lane that is not locked. */
    fun canTrim(id: Long): Boolean = locate(id)?.let { l -> l.trackId !in lockedTracks && assets[l.clip.assetId]?.isImage == false } == true

    /** Every time the magnet knows apart from the lane being trimmed: the other lanes' cuts, beats and flags. */
    fun trimCatches(): LongArray {
        val t = trimSession ?: return LongArray(0)
        val out = ArrayList<Long>(markers)
        for (tr in tracks) for (c in tr.clips) { if (tr.id != t.trackId) { out += c.startUs; out += c.endUs }; if (c.id != t.orig.id) out += c.beatTimes }
        return out.toLongArray()
    }

    /** Writes the trim being made (and anything it pushed) into the project, without an undo step of its own. */
    private fun stageTrim() {
        val t = trimSession ?: return
        val updated = trimmedClip(t)
        if (updated == t.orig) return
        val lane = trimLaneNow()
        var ts = tracks.map { tr -> if (tr.id == t.trackId) tr.copy(clips = lane) else tr }
        if (t.trackId == V0) ts = ripple(ts, t.orig.endUs, updated.durationUs - t.orig.durationUs)
        tracks = normalize(ts)
    }

    private fun snapFrame(us: Long): Long {
        val f = trimFrameUs()
        return (us + f / 2) / f * f
    }

    /** Moves the start of the selection; the end stays. [preview] shows the frame there. */
    fun setTrimIn(us: Long, preview: Boolean = true, snap: Boolean = true) {
        val t = trimSession ?: return
        val end = trimEndUs
        val maxSrcLen = (minOf(roomLeft(t), unlimited) * trimAvgSpeed).toLong().coerceAtLeast(0L)
        val v = if (snap) snapFrame(us) else us
        trimIn = v.coerceIn(maxOf(0L, trimOut - maxSrcLen), trimOut - MIN_CLIP_US)
        // On a free lane the right edge stays where it is and the start moves.
        if (!t.onV0) trimStartUs = end - trimLengthUs
        if (preview) trimSeek(trimIn, fast = true)
    }

    fun setTrimOut(us: Long, preview: Boolean = true, snap: Boolean = true) {
        val t = trimSession ?: return
        val maxSrcLen = (minOf(roomRight(t), unlimited) * trimAvgSpeed).toLong()
        val v = if (snap) snapFrame(us) else us
        trimOut = v.coerceIn(trimIn + MIN_CLIP_US, minOf(t.asset.durationUs, trimIn + maxSrcLen))
        if (preview) trimSeek(trimOut - trimFrameUs(), fast = true)
    }

    /** A preset length: kept from the start where it fits, otherwise pulled back from the end of the source. */
    fun setTrimDuration(d: Long) {
        val t = trimSession ?: return
        if (trimBySpeed) {
            setTrimLengthBySpeed(d)
            return
        }
        // [d] is timeline length; at this speed it takes d × speed of the source.
        val len = (minOf(d, roomRight(t)) * trimAvgSpeed).toLong().coerceIn(MIN_CLIP_US, t.asset.durationUs)
        var inUs = trimIn
        if (inUs + len > t.asset.durationUs) inUs = t.asset.durationUs - len
        trimIn = inUs
        trimOut = inUs + len
        trimSeek(trimIn)
    }

    fun resetTrim() {
        val t = trimSession ?: return
        trimSpeed = 1f
        trimRamp = emptyList()
        trimIn = 0L
        trimOut = minOf(t.asset.durationUs, roomRight(t))
        trimSeek(trimIn)
    }

    /**
     * Shows source time [us]. [fast], while a finger moves: the next frame is asked for only once the last has arrived,
     * so the picture keeps up with the finger instead of falling behind a queue of seeks.
     */
    fun trimSeek(us: Long, fast: Boolean = false) {
        val t = trimSession ?: return
        trimPos = us.coerceIn(0L, t.asset.durationUs)
        if (fast && trimPlayer.playbackState == Player.STATE_BUFFERING) { trimSeekWanted = true; return }
        trimSeekWanted = false
        // The proxy is quick to seek exactly; a full-size file lands on its nearest keyframe while moving.
        trimPlayer.setSeekParameters(if (fast && playProxies[t.asset.id] == null) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        trimPlayer.seekTo(trimPos / 1000L)
    }
    private var trimSeekWanted = false
    private var trimShown = false

    /** If the page's picture still has nothing on it (its view came after the frame did), the frame is drawn again. */
    fun trimWake() {
        if (trimSession == null || trimShown || trimPlaying) return
        // A seek to the very place it is at does nothing, so a hair beside it.
        trimPlayer.seekTo(trimPos / 1000L + 1L)
    }

    /** Moves the trim page's playhead by whole frames, within the clip. */
    fun trimStep(frames: Int) {
        if (trimSession == null) return
        if (trimPlaying) trimTogglePlay()
        val f = trimFrameUs()
        trimSeek((trimPos + f / 2 + frames * f).let { it - it % f }.coerceIn(trimIn, maxOf(trimIn, trimOut - f)))
    }

    /** The clip starts (or ends) at the playhead. */
    fun trimStartHere() { if (trimPos > trimIn && trimPos < trimOut) { setTrimIn(trimPos); trimSettle(); trimMark() } }
    fun trimEndHere() { if (trimPos > trimIn && trimPos < trimOut) { val at = trimPos; setTrimOut(at); trimSeek(minOf(at, trimOut)); trimMark() } }

    /** True where the trim page can cut the clip in two. */
    val canTrimSplit: Boolean get() = trimSession != null && trimLocalOf(trimPos) >= MIN_CLIP_US && trimLocalOf(trimPos) <= trimLengthUs - MIN_CLIP_US

    /** Cuts the clip in two at the playhead and goes on with the right piece; one step of the page's undo. */
    fun trimSplit() {
        if (!canTrimSplit) return
        val t = trimSession ?: return
        val src = trimPos
        stageTrim()
        val c = locate(t.orig.id)?.clip ?: return
        val (left, right) = halves(c, c.localOfSrc(src).coerceIn(MIN_CLIP_US, c.durationUs - MIN_CLIP_US))
        tracks = normalize(withClip(c.id) { listOf(left, right) })
        val l = locate(right.id) ?: return
        selectedClipId = right.id
        startTrimOn(l, t.asset)
        trimMark()
        confirmTick++
    }

    /** After a drag: the exact frame. */
    fun trimSettle() = trimSeek(trimPos)

    fun trimTogglePlay() {
        if (trimPlaying) {
            trimPlayer.pause()
            trimPlaying = false
            return
        }
        if (trimPos < trimIn || trimPos >= trimOut - trimFrameUs()) trimSeek(trimIn)
        trimPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(trimSpeedAtSrc(trimPos))
        trimPlayer.play()
        trimPlaying = true
    }

    /** Each frame while the trim page plays: follows the player and loops back at the end of the selection. */
    fun trimTick() {
        if (!trimPlaying) return
        trimPos = trimPlayer.currentPosition * 1000L
        // Along a curve the player's speed follows it, changed only when it has moved enough to matter.
        if (trimRamp.isNotEmpty()) {
            val want = trimSpeedAtSrc(trimPos)
            if (kotlin.math.abs(want - trimPlayer.playbackParameters.speed) > want * 0.015f) trimPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(want)
        }
        if (trimPos >= trimOut) {
            trimPlayer.pause()
            trimPlaying = false
            trimSeek(trimIn)
        }
    }

    /** Keeps the new trim. On V0 everything after the clip moves by the change in length, as with any V0 trim. */
    /** Keeps everything done on the trim page, across all the clips visited, as one undo step. */
    fun applyTrim() {
        val t = trimSession ?: return
        stageTrim()
        val before = trimBeforeAll
        trimBeforeAll = null
        if (before != null && before != tracks) {
            pushUndo(before)
            apply(tracks)
        }
        selectedClipId = t.orig.id
        endTrimPage()
    }

    /** Cancel: everything on the lane goes back to how it was when the trim page opened. */
    fun closeTrim() {
        trimBeforeAll?.let { apply(it, save = true) }
        trimBeforeAll = null
        endTrimPage()
    }

    private fun endTrimPage() {
        trimPlayer.pause()
        trimPlayer.clearMediaItems()
        trimPlaying = false
        trimSession = null
        syncLayers(true)
    }

    // ---- reordering lanes ----------------------------------------------------------

    /** The lane being dragged up or down by its header, if any. */
    var reorderingTrack by mutableStateOf<Int?>(null)
        private set
    private var reorderBefore: List<Track>? = null

    /** Long-press on a lane's header picks the lane up. V0 is the base and stays put. */
    fun reorderStart(trackId: Int): Boolean {
        if (trackId == V0 || tracks.none { it.id == trackId }) return false
        pause()
        reorderBefore = tracks
        reorderingTrack = trackId
        return true
    }

    /** The dragged lane is over lane [overId]: it takes that lane's place if rule 1 allows it. */
    fun reorderOver(overId: Int) {
        val id = reorderingTrack ?: return
        if (overId == id) return
        val list = tracks.toMutableList()
        val from = list.indexOfFirst { it.id == id }
        val to = list.indexOfFirst { it.id == overId }
        if (from < 0 || to < 0) return
        list.add(to, list.removeAt(from))
        // No video layer below the base.
        if (list.take(list.indexOfFirst { it.id == V0 }).any { it.video }) return
        tracks = list
        hapticTick++
    }

    fun reorderEnd() {
        val before = reorderBefore
        reorderBefore = null
        reorderingTrack = null
        if (before != null && before.map { it.id } != tracks.map { it.id }) {
            pushUndo(before)
            confirmTick++
            apply(tracks)
        }
    }

    // ---- picking a clip up and putting it down somewhere else ------------------------

    /** Long-press on a clip picks it up. It stays where it is, greyed, until it is dropped. */
    fun moveStart(clipId: Long): Boolean {
        val l = locate(clipId) ?: return false
        if (l.trackId in lockedTracks) return false
        // A clip of a group takes the whole group with it, unless the group has picture on V0 and this is one of its
        // other clips (that slides alone, against the picture), or its V0 clips are not side by side.
        moveGroup = null
        val all = if (l.clip.group != 0L) groupMembers(l.clip) else emptyList()
        if (all.size > 1) {
            val onV0 = all.filter { it.trackId == V0 }
            val v0 = tracks.first { it.id == V0 }.clips.sortedBy { it.startUs }
            val slots = onV0.map { m -> v0.indexOfFirst { it.id == m.clip.id } }.sorted()
            val sideBySide = slots.zipWithNext().all { (a, b) -> b == a + 1 }
            if (onV0.isEmpty() || (l.trackId == V0 && sideBySide)) {
                if (all.any { it.trackId in lockedTracks }) { tell("A lane in this group is locked"); return false }
                moveGroup = all
            }
        }
        cutMarksHidden = true
        pause()
        moveOrig = l
        movingClipId = clipId
        selectedClipId = clipId
        updateStill()
        return true
    }

    /**
     * The picked-up clip has travelled [deltaUs] sideways and the finger is over lane [laneKey]
     * (null: stay on its own lane). Video and audio clips stay on lanes of their own kind.
     */
    fun moveDrag(deltaUs: Long, laneKey: Int?) {
        val l = moveOrig ?: return
        val together = moveGroup
        if (together != null) {
            // A group only slides sideways; each clip stays on its own lane.
            val onV0 = together.filter { it.trackId == V0 }
            if (onV0.isNotEmpty()) {
                // Its picture on V0 goes into a cut as one piece; the rest follow by the same distance.
                drop = cut(onV0.minOf { it.clip.startUs } + deltaUs, onV0.sumOf { it.clip.durationUs }, onV0.map { it.clip.id }.toSet())
            } else {
                val want = l.clip.startUs + deltaUs.coerceAtLeast(-together.minOf { it.clip.startUs })
                drop = DropTarget(l.trackId, snap(want, l.clip.durationUs, l.clip.id, together.map { it.clip.id }.toSet()), l.clip.durationUs)
            }
            return
        }
        val video = tracks.first { it.id == l.trackId }.video
        // A caption stays on caption layers: its own, or another one it is dragged over.
        val target = if (l.clip.isCaption) tracks.firstOrNull { it.id == laneKey && it.captions && it.id !in lockedTracks }?.id ?: l.trackId
            else if (laneKey == null) l.trackId else targetLane(video, laneKey, l.clip.id)
        drop = slot(target, l.clip.startUs + deltaUs, l.clip.durationUs, l.clip.id)
    }

    fun moveEnd() {
        val l = moveOrig ?: return
        val d = drop
        val together = moveGroup
        moveOrig = null
        moveGroup = null
        movingClipId = null
        clearDrop()
        if (d == null) return
        if (together != null) { moveTogether(l, together, d); return }
        val c = l.clip
        val v0 = tracks.first { it.id == V0 }.clips
        if (d.trackId == l.trackId && (if (l.trackId == V0) d.index == v0.indexOfFirst { it.id == c.id } else d.startUs == c.startUs)) return
        val video = tracks.first { it.id == l.trackId }.video
        var ts = withClip(c.id) { emptyList() }
        if (d.trackId == V0) {
            ts = insertV0(ts, c, d.index)
            // Rule 7: V0 grew at the cut. (Reordering within V0 leaves its length alone, so nothing ripples.)
            if (l.trackId != V0) ts = ripple(ts, v0.take(d.index).sumOf { it.durationUs }, c.durationUs)
        } else {
            ts = insert(pushed(ts, d, c.id), c, d.trackId, video, d.startUs)
            // Rule 7: V0 shrank where the clip used to be.
            if (l.trackId == V0) ts = ripple(ts, c.endUs, -c.durationUs)
        }
        confirmTick++
        commit(ts)
        selectedClipId = c.id
    }

    /** Puts down a group: its V0 clips into the cut chosen, and every other member moved by the same distance. */
    private fun moveTogether(l: Located, members: List<Located>, d: DropTarget) {
        val ids = members.map { it.clip.id }.toSet()
        val onV0 = members.filter { it.trackId == V0 }.sortedBy { it.clip.startUs }
        var ts: List<Track> = tracks
        val delta: Long
        if (onV0.isNotEmpty()) {
            val rest = tracks.first { it.id == V0 }.clips.filter { it.id !in ids }.sortedBy { it.startUs }.toMutableList()
            rest.addAll(d.index.coerceIn(0, rest.size), onV0.map { it.clip })
            val packed = pack(rest)
            delta = packed.first { it.id == onV0.first().clip.id }.startUs - onV0.first().clip.startUs
            ts = ts.map { if (it.id == V0) it.copy(clips = packed) else it }
        } else {
            delta = d.startUs - l.clip.startUs
        }
        // The clips on other lanes move by the same distance, never before the start of the timeline.
        val others = members.filter { it.trackId != V0 }
        val shift = if (others.isEmpty()) 0L else delta.coerceAtLeast(-others.minOf { it.clip.startUs })
        if (shift != 0L) ts = ts.map { t ->
            val mine = if (t.id == V0) emptyList() else t.clips.filter { it.id in ids }
            if (mine.isEmpty()) t else t.copy(clips = settle(t.clips.filter { it.id !in ids }, mine.map { it.copy(startUs = it.startUs + shift) }))
        }
        if (ts == tracks) return
        confirmTick++
        commit(ts)
        selectedClipId = l.clip.id
    }

    /** A lane's [rest] of clips with the [fixed] ones in place: any clip of the rest in their way is pushed along, in order. */
    private fun settle(rest: List<Clip>, fixed: List<Clip>): List<Clip> {
        val out = ArrayList<Clip>(fixed)
        var floor = 0L
        for (o in rest.sortedBy { it.startUs }) {
            var s = maxOf(o.startUs, floor)
            var again = true
            while (again) {
                again = false
                for (f in fixed) if (s < f.endUs && s + o.durationUs > f.startUs) { s = f.endUs; again = true }
            }
            out += o.copy(startUs = s)
            floor = s + o.durationUs
        }
        return out.sortedBy { it.startUs }
    }

    // ---- groups: clips that move, copy and delete together ------------------------------------------------------

    /** While clips are being picked for a group: the ones picked so far; null otherwise. */
    var groupPick by mutableStateOf<Set<Long>?>(null)
        private set
    private var groupPickFrom = 0L

    /** Every clip of [c]'s group in timeline order; just [c] when it is in none. */
    fun groupMembers(c: Clip): List<Located> {
        if (c.group == 0L) return listOfNotNull(locate(c.id))
        val out = ArrayList<Located>()
        for (t in tracks) for (k in t.clips) if (k.group == c.group) out += Located(t.id, k, k.startUs)
        return out.sortedBy { it.startUs }
    }

    /** The Group button: starts picking clips, beginning with the selected one. */
    fun startGroupPick() {
        val c = selectedClipId?.let(::locate)?.clip ?: return
        pause()
        groupPickFrom = c.group
        groupPick = groupMembers(c).map { it.clip.id }.toSet()
        actionClipId = null
        tell("Tap the clips to group, then Done")
    }

    /** A tap on a clip while picking: in, or out again. A clip of another group brings its whole group. */
    fun toggleGroupPick(clipId: Long) {
        val picked = groupPick ?: return
        val l = locate(clipId) ?: return
        if (l.trackId in lockedTracks) { tell("That lane is locked"); return }
        val unit = if (l.clip.group != 0L && l.clip.group != groupPickFrom) groupMembers(l.clip).map { it.clip.id }.toSet() else setOf(clipId)
        groupPick = if (clipId in picked) picked - unit else picked + unit
        hapticTick++
    }

    fun cancelGroupPick() {
        groupPick = null
        groupPickFrom = 0L
    }

    /** Done: the picked clips become one group (two at least); one undo step. */
    fun finishGroupPick() {
        val picked = groupPick ?: return
        val from = groupPickFrom
        if (picked.size < 2) {
            // Nothing left to hold together: a group that was being changed is dissolved.
            cancelGroupPick()
            if (from != 0L) commit(tracks.map { t -> t.copy(clips = t.clips.map { if (it.group == from) it.copy(group = 0L) else it }) })
            return
        }
        if (tracks.any { t -> t.id in lockedTracks && t.clips.any { it.id in picked } }) { tell("A picked clip is on a locked lane"); return }
        val id = if (from != 0L) from else (tracks.flatMap { it.clips }.maxOfOrNull { it.group } ?: 0L) + 1
        cancelGroupPick()
        commit(tracks.map { t ->
            t.copy(clips = t.clips.map { c ->
                when {
                    c.id in picked -> c.copy(group = id)
                    from != 0L && c.group == from -> c.copy(group = 0L)
                    else -> c
                }
            })
        })
        tell("Grouped ${picked.size} clips")
    }

    /** The Ungroup button: the selected clip's group is dissolved; its clips stay where they are. */
    fun ungroupSelected() {
        val g = selectedClipId?.let(::locate)?.clip?.group ?: return
        if (g == 0L) return
        commit(tracks.map { t -> t.copy(clips = t.clips.map { if (it.group == g) it.copy(group = 0L) else it }) })
        tell("Ungrouped")
    }

    override fun onCleared() {
        voice?.cancel()
        layers.values.forEach { it.release() }
        still.release()
        scrub.release()
        proxyBuilder.release()
        scopes.release()
        GradeGl.scopeSink = null
        saver.close()
    }
}

/** A fold across the window: half open or flat, along the width (tabletop) or the height, and where it is in window pixels. */
data class Fold(val halfOpen: Boolean, val horizontal: Boolean, val top: Int, val bottom: Int)
