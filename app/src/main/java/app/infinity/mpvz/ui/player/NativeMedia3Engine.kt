/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.infinity.mpvz.ui.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.SurfaceView
import java.io.File
import app.infinity.mpvz.R
import org.json.JSONArray
import org.json.JSONObject
import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.text.CueGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.DefaultRenderersFactory
import app.infinity.mpvz.utils.device.AdaptiveBufferManager
import androidx.media3.common.audio.AudioProcessor
import app.infinity.mpvz.ui.player.audio.AudioOutputRouter
import app.infinity.mpvz.ui.player.audio.AudioOutputType
import app.infinity.mpvz.ui.player.audio.DownmixLimiterAudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.extractor.metadata.Chapter
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import app.infinity.mpvz.ui.player.buffer.AndroidOffHeapSlabAllocator
import app.infinity.mpvz.ui.player.buffer.AndroidSystemMemoryGuard
import app.infinity.mpvz.ui.player.buffer.OffHeapStreamConfig
import app.infinity.mpvz.ui.player.buffer.OffHeapStreamSessionManager
import app.infinity.mpvz.ui.player.buffer.OkHttpStreamOpener
import app.infinity.mpvz.ui.player.buffer.ReadAheadHttpDataSourceFactory
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import app.infinity.mpvz.preferences.AudioPreferences
import app.infinity.mpvz.preferences.PlayerPreferences
import app.infinity.mpvz.preferences.SubtitlesPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.pow

data class NativePlaybackSnapshot(
  val isPlaying: Boolean = false,
  val isReady: Boolean = false,
  val isBuffering: Boolean = false,
  val isLoading: Boolean = false,
  val isEnded: Boolean = false,
  val positionMs: Long = 0L,
  val durationMs: Long = 0L,
  val totalBufferedDurationMs: Long = 0L,
  val videoWidth: Int = 0,
  val videoHeight: Int = 0,
  val videoMimeType: String? = null,
  val videoCodec: String? = null,
  val videoDecoder: String? = null,
  val audioDecoder: String? = null,
  val videoDynamicRange: String? = null,
  val videoColorSpace: String? = null,
  val videoBitrate: Int = 0,
  val audioCodec: String? = null,
  val audioBitrate: Int = 0,
  val audioChannels: Int = 0,
  val audioSampleRate: Int = 0,
  val speed: Float = 1f,
  val streamBufferedBytes: Long = 0L,
  val streamBufferCapacityBytes: Long = 0L,
  val subtitleTracks: List<NativeTrack> = emptyList(),
  val audioTracks: List<NativeTrack> = emptyList(),
  val chapters: List<NativeChapter> = emptyList(),
)

data class NativeTrack(
  val groupIndex: Int,
  val trackIndex: Int,
  val type: Int,
  val label: String,
  val language: String?,
  val selected: Boolean,
  val formatId: String? = null,
  val external: Boolean = false,
)

private data class NativeSubtitleSelection(
  val groupId: String?,
  val formatId: String?,
  val label: String?,
  val language: String?,
  val mimeType: String?,
  val codecs: String?,
)

data class AspectTimeSegment(
  val startMs: Long,
  val endMs: Long,
  val ratio: Float,
)

data class NativeChapter(
  val title: String,
  val startSeconds: Float,
)

/** A source-local Android Media3 playback engine. */
class NativeMedia3Engine(
  private val context: Context,
) : KoinComponent {
  private val audioPreferences: AudioPreferences by inject()
  private val playerPreferences: PlayerPreferences by inject()
  private val subtitlesPreferences: SubtitlesPreferences by inject()
  private val okHttpClient: OkHttpClient by inject()
  private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val loopHandler = Handler(Looper.getMainLooper())
  private var dialogueBoostJob: Job? = null
  private var pendingAudioRouteRestoreRunnable: Runnable? = null
  private var preRenegotiationTrackParams: TrackSelectionParameters? = null
  private val appContext = context.applicationContext
  private val logTag = "mpvZero-Media3"
  private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
    .setAllowCrossProtocolRedirects(true)
    .setConnectTimeoutMs(15_000)
    .setReadTimeoutMs(30_000)
  private val streamHttpClient = okHttpClient.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .build()
  private val offHeapStreamCapacityBytes =
    AdaptiveBufferManager.getMedia3StreamBufferMb(context.applicationContext).toLong() * 1024L * 1024L
  private val offHeapStreamConfig = OffHeapStreamConfig(capacityBytes = offHeapStreamCapacityBytes)
  private val httpStreamOpener = OkHttpStreamOpener(streamHttpClient)
  private val offHeapSessionManager = OffHeapStreamSessionManager(
    config = offHeapStreamConfig,
    opener = httpStreamOpener,
    slabAllocator = AndroidOffHeapSlabAllocator,
    memoryGuard = AndroidSystemMemoryGuard(
      context = context.applicationContext,
      minGuaranteedForwardBytes = offHeapStreamConfig.minGuaranteedForwardBytes,
    ),
  )
  private val readAheadHttpDataSourceFactory = ReadAheadHttpDataSourceFactory(
    upstreamFactory = httpDataSourceFactory,
    sessionManager = offHeapSessionManager,
    opener = httpStreamOpener,
    onSourceLengthResolved = { resolvedUri, totalBytes ->
      if (totalBytes > 0L) {
        loopHandler.post {
          if (sourceSizeBytes <= 0L && preparationUri == resolvedUri) {
            sourceSizeBytes = totalBytes
            publishSnapshot()
          }
        }
      }
    },
  )
  // Direct streaming into off-heap SharedMemory + lean Dalvik queue without flash I/O thrashing
  private val dataSourceFactory = DefaultDataSource.Factory(context.applicationContext, readAheadHttpDataSourceFactory)
  private val assHandler = AssHandler(renderType = AssRenderType.OVERLAY_CANVAS)
  private val assSubtitleParserFactory = AssSubtitleParserFactory(assHandler)

  /**
   * Tracks whether the sound is leaving through the phone speaker, wired headphones, or Bluetooth.
   * The downmix/crossfeed stage is tuned per route: speaker bypasses downmixing completely,
   * while headphones/IEM activate stereo downmixing and binaural crossfeed.
   */
  private var lastHandledRoute: AudioOutputType? = null
  private val audioOutputRouter: AudioOutputRouter by inject()
  private val routeObserver: (AudioOutputType) -> Unit = ::handleAudioRouteChanged

  private fun handleAudioRouteChanged(newOutput: AudioOutputType) {
    val isSpeaker = newOutput == AudioOutputType.Speaker
    val previousRoute = lastHandledRoute
    lastHandledRoute = newOutput
    Log.i(logTag, "Audio output route resolved: $newOutput (isSpeaker=$isSpeaker, prev=$previousRoute)")

    registeredAudioProcessor.get()?.apply {
      bypassDownmix = isSpeaker
      enableBinauralCrossfeed = !isSpeaker
      enableStereoCrossfeed = !isSpeaker
      enableLfeMixing = !isSpeaker
      crossfeedStrength = newOutput.crossfeedStrength
    }

    val prevIsSpeaker = previousRoute == AudioOutputType.Speaker
    val routeModeChanged = previousRoute != null && prevIsSpeaker != isSpeaker
    if (routeModeChanged) {
      runCatching {
        if (player.playbackState != Player.STATE_IDLE) {
          Log.i(logTag, "Route mode changed ($previousRoute -> $newOutput): Re-negotiating AudioTrack format")
          pendingAudioRouteRestoreRunnable?.let { loopHandler.removeCallbacks(it) }
          val baselineParams = preRenegotiationTrackParams ?: player.trackSelectionParameters
          preRenegotiationTrackParams = baselineParams
          // Temporarily disable audio track renderer so MediaCodecAudioRenderer resets AudioSink & releases old AudioTrack
          player.trackSelectionParameters = baselineParams.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()

          val restoreRunnable = Runnable {
            pendingAudioRouteRestoreRunnable = null
            val paramsToRestore = preRenegotiationTrackParams
            preRenegotiationTrackParams = null
            runCatching {
              if (paramsToRestore != null && player.playbackState != Player.STATE_IDLE) {
                player.trackSelectionParameters = paramsToRestore
              }
            }
          }
          pendingAudioRouteRestoreRunnable = restoreRunnable
          loopHandler.postDelayed(restoreRunnable, 80L)
        }
      }.onFailure { e ->
        Log.e(logTag, "Failed to re-negotiate AudioTrack on route switch", e)
      }
    }
  }

  /** Most recent audio processor handed to the sink, kept so route changes can retune it. */
  private val registeredAudioProcessor = java.util.concurrent.atomic.AtomicReference<DownmixLimiterAudioProcessor?>(null)

  private val extractorsFactory: ExtractorsFactory =
    androidx.media3.extractor.DefaultExtractorsFactory()
      .withAssMkvSupport(assSubtitleParserFactory, assHandler)
  private val loadErrorHandlingPolicy = object : DefaultLoadErrorHandlingPolicy() {
    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
      when (dataType) {
        C.DATA_TYPE_MEDIA,
        C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE,
        C.DATA_TYPE_MANIFEST,
        -> 6
        else -> super.getMinimumLoadableRetryCount(dataType)
      }

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
      val superDelay = super.getRetryDelayMsFor(loadErrorInfo)
      if (superDelay == C.TIME_UNSET) return C.TIME_UNSET
      val err = loadErrorInfo.exception
      if (err is HttpDataSource.InvalidResponseCodeException &&
        err.responseCode in setOf(400, 401, 403, 404, 410)
      ) {
        return C.TIME_UNSET
      }
      return minOf(5_000L, superDelay)
    }
  }
  private val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
    .setSubtitleParserFactory(assSubtitleParserFactory)
    .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
  private val player = ExoPlayer.Builder(context.applicationContext)
    .setLoadControl(
      run {
        val specs = AdaptiveBufferManager.getOrResolveSpecs(context.applicationContext)
        val startBufferMs = if (specs.isLowRam || specs.totalRamMb < 3500) 1_500 else 2_000
        val targetDalvikMb = AdaptiveBufferManager.computeMedia3DalvikMb(specs.maxHeapMb, specs.isLowRam)
        val allocator = DefaultAllocator(true, androidx.media3.common.C.DEFAULT_BUFFER_SEGMENT_SIZE)
        DynamicLoadControl(targetDalvikMb, allocator, startBufferMs)
      },
    )
    // Xiaomi's 4K HDR decoder can report no loading progress while the SurfaceView and codec are
    // being handed over from MPV. Set a generous 2-minute watchdog to prevent premature fallback.
    .setStuckBufferingDetectionTimeoutMs(120_000)
    .setMediaSourceFactory(mediaSourceFactory)
    .setRenderersFactory(
      object : DefaultRenderersFactory(context.applicationContext) {
        override fun buildAudioSink(
          context: Context,
          enableFloatOutput: Boolean,
          enableAudioTrackPlaybackParams: Boolean
        ): AudioSink? {
          val activeOutput = audioOutputRouter.currentOutput
          val isSpeaker = activeOutput == AudioOutputType.Speaker
          Log.i(logTag, "Building AudioSink: activeOutput=$activeOutput, isSpeaker=$isSpeaker (Zero-Downmix on Speaker)")
          val downmixLimiterProcessor = DownmixLimiterAudioProcessor().apply {
            dialogueBoostGain = audioPreferences.dialogueBoost.get().gain
            // Speaker -> Zero Downmixing (bypass). Headphones/IEM -> Stereo Downmixing
            bypassDownmix = isSpeaker
            enableLfeMixing = !isSpeaker
            enableBinauralCrossfeed = !isSpeaker
            enableStereoCrossfeed = !isSpeaker
            outputFloatingPoint = false // PCM 16-bit guarantees 100% stability on Qualcomm Audio HAL
          }
          registeredAudioProcessor.set(downmixLimiterProcessor)
          return DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf(downmixLimiterProcessor))
            .setAudioCapabilities(androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(context))
            .setEnableFloatOutput(false) // Prevent Snapdragon ADSP crash on analog stereo jack
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()
        }
      }
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        .setEnableDecoderFallback(true)
        .withAssSupport(assHandler)
    )
    .build()
  private var attachedView: PlayerView? = null
  private val externalAssEnabled = mutableMapOf<String, Boolean>()
  private var subtitleScale = 1f
  // Aspect Map (JSON) Controller for Shifting IMAX Films
  private var activeAspectSegments: List<AspectTimeSegment> = emptyList()
  private var lastAppliedResizeMode: Int? = null
  private var lastAppliedSegmentIndex: Int = -1
  private var isManualAspectOverride: Boolean = false
  private var subtitlePosition = 100
  private var subtitleFontSize = 55
  private var subtitleFontFamily = "sans-serif"
  private var subtitleBold = false
  private var subtitleItalic = false
  private var subtitleTextColor = android.graphics.Color.WHITE
  private var subtitleBorderColor = android.graphics.Color.BLACK
  private var subtitleBackgroundColor = android.graphics.Color.TRANSPARENT
  private var subtitleBorderSize = 3
  private var subtitlePresentationVisible = true
  private val subtitleStyleRunnable = Runnable { configureSubtitleView() }
  private val subtitleViewRunnable = Runnable { configureSubtitleView() }
  private var loopASeconds: Double? = null
  private var loopBSeconds: Double? = null
  private var pendingSeekPositionMs: Long? = null
  private var pendingSeekDisplayPositionMs: Long? = null
  private var pendingInitialSeekPositionMs: Long? = null
  var lastKnownPositionMs: Long = 0L
    private set
  val lastKnownPosition: Long
    get() = maxOf(lastKnownPositionMs, runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L))
  var lastKnownDurationMs: Long = 0L
    private set
  val lastKnownDuration: Long
    get() = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: lastKnownDurationMs
  private var pendingExternalSelectionId: String? = null
  private var pendingExternalSelectionLabel: String? = null
  var hasIntentExplicitSubtitleSelection: Boolean = false
  private val activeSubtitleUris = mutableMapOf<String, String>()
  private val activeSubtitleLabels = mutableMapOf<String, String>()
  private val seekRunnable = Runnable {
    val positionMs = pendingSeekPositionMs ?: return@Runnable
    pendingSeekPositionMs = null
    val targetMs = positionMs.coerceAtLeast(0L)
    pendingSeekDisplayPositionMs = targetMs
    // The source is prepared once with a seek-capable extractor. Seeking only moves the existing
    // extractor/decoder forward; it never rebuilds the MediaSource or flushes the surface.
    player.seekTo(targetMs)
    publishPlaybackSnapshot()
  }
  private val timelineRunnable = object : Runnable {
    override fun run() {
      // Keep the subtitle clock alive while paused, buffering, and immediately
      // after a seek. MPV renders from its current clock in all of these states.
      if (player.currentMediaItem == null) return
      publishPlaybackSnapshot()
      val currentPosMs = player.currentPosition.coerceAtLeast(0L)
      if (currentPosMs > 0L) lastKnownPositionMs = currentPosMs
      if (activeAspectSegments.isNotEmpty()) {
        val segmentIndex = activeAspectSegments.indexOfFirst { currentPosMs in it.startMs..it.endMs }
        if (segmentIndex != -1 && segmentIndex != lastAppliedSegmentIndex) {
          lastAppliedSegmentIndex = segmentIndex
          isManualAspectOverride = false
          val segment = activeAspectSegments[segmentIndex]
          val targetMode = if (segment.ratio < 2.0f) {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT // IMAX: 100% full height, 0% frame cut
          } else {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM // Scope: fills 20:9 width
          }
          lastAppliedResizeMode = targetMode
          attachedView?.post {
            attachedView?.resizeMode = targetMode
            attachedView?.requestLayout()
          }
        }
      }
      // Keep the seekbar responsive without forcing a 10 Hz Compose/native snapshot loop on a
      // 4K HDR decoder. Direct commands remain immediate; the UI only needs a quarter-second tick.
      loopHandler.postDelayed(this, 250L)
    }
  }
  private val loopRunnable = object : Runnable {
    override fun run() {
      val a = loopASeconds
      val b = loopBSeconds
      if (a != null && b != null && b > a && player.currentPosition >= (b * 1000.0).toLong()) {
        player.seekTo((a * 1000.0).toLong())
        if (!player.isPlaying) player.play()
      }
      if (a != null && b != null) loopHandler.postDelayed(this, 150L)
    }
  }
  private var subtitleStyle = CaptionStyleCompat(
    android.graphics.Color.WHITE,
    android.graphics.Color.TRANSPARENT,
    android.graphics.Color.TRANSPARENT,
    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
    android.graphics.Color.BLACK,
    null,
  )
  private val _snapshot = MutableStateFlow(NativePlaybackSnapshot())
  val snapshot: StateFlow<NativePlaybackSnapshot> = _snapshot.asStateFlow()
  private val _positionMs = MutableStateFlow(0L)
  val positionMs: StateFlow<Long> = _positionMs.asStateFlow()
  private val _subtitleCueText = MutableStateFlow("")
  val subtitleCueText: StateFlow<String> = _subtitleCueText.asStateFlow()
  private var selectedNativeSubtitleKey: Pair<Int, Int>? = null
  private val _hasRenderedFirstFrame = MutableStateFlow(false)
  val hasRenderedFirstFrame: StateFlow<Boolean> = _hasRenderedFirstFrame.asStateFlow()
  val currentPlayer: Player get() = player
  val currentAudioSessionId: Int get() = player.audioSessionId
  var onEnded: (() -> Unit)? = null
  var onError: ((PlaybackException) -> Unit)? = null
  var onAudioSessionIdChanged: ((Int) -> Unit)? = null
  private var endedUri: Uri? = null
  private var metadataChapters: List<NativeChapter> = emptyList()
  private var preparationStartedAtMs: Long = 0L
  private var preparationUri: Uri? = null
  private var sourceSizeBytes: Long = 0L
  private var videoDecoderName: String? = null
  private var audioDecoderName: String? = null
  private var selectedNativeSubtitleSelection: NativeSubtitleSelection? = null
  private var restoringNativeSubtitleSelection = false

  private val analyticsListener = object : AnalyticsListener {
    override fun onVideoDecoderInitialized(
      eventTime: AnalyticsListener.EventTime,
      decoderName: String,
      initializedTimestampMs: Long,
      initializationDurationMs: Long,
    ) {
      videoDecoderName = decoderName
      publishSnapshot()
    }

    override fun onAudioDecoderInitialized(
      eventTime: AnalyticsListener.EventTime,
      decoderName: String,
      initializedTimestampMs: Long,
      initializationDurationMs: Long,
    ) {
      audioDecoderName = decoderName
      publishSnapshot()
    }

    override fun onAudioSessionIdChanged(
      eventTime: AnalyticsListener.EventTime,
      audioSessionId: Int,
    ) {
      if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId > 0) {
        onAudioSessionIdChanged?.invoke(audioSessionId)
      }
    }
  }

  private val listener = object : Player.Listener {
    override fun onRenderedFirstFrame() {
      val uri = player.currentMediaItem?.localConfiguration?.uri
      val elapsed = preparationStartedAtMs.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it }
      Log.d(logTag, "first frame rendered uri=$uri prepareElapsedMs=$elapsed")
      _hasRenderedFirstFrame.value = true
      attachedView?.post {
        configureSubtitleView()
      }
    }
    override fun onPlaybackStateChanged(playbackState: Int) {
      if (playbackState == Player.STATE_READY) {
        pendingSeekDisplayPositionMs = null
        val initialSeek = pendingInitialSeekPositionMs
        if (initialSeek != null && initialSeek > 0L) {
          pendingInitialSeekPositionMs = null
          if (kotlin.math.abs(player.currentPosition - initialSeek) > 1500L) {
            Log.i(logTag, "Enforcing initial resume seek to $initialSeek ms (current=${player.currentPosition} ms)")
            player.seekTo(initialSeek)
          }
        }
      }
      Log.d(logTag, "playback state=$playbackState uri=${player.currentMediaItem?.localConfiguration?.uri}")
      if (playbackState == Player.STATE_ENDED) {
        val uri = player.currentMediaItem?.localConfiguration?.uri
        if (uri != null && uri != endedUri) {
          endedUri = uri
          onEnded?.invoke()
        }
      }
    }
    override fun onPositionDiscontinuity(
      oldPosition: Player.PositionInfo,
      newPosition: Player.PositionInfo,
      reason: Int,
    ) {
      pendingSeekDisplayPositionMs = null
      pendingInitialSeekPositionMs = null
    }
    override fun onPlayerError(error: PlaybackException) {
      Log.e(logTag, "player error uri=${player.currentMediaItem?.localConfiguration?.uri}", error)
      onError?.invoke(error)
    }

    override fun onCues(cueGroup: CueGroup) {
      if (_subtitleCueText.subscriptionCount.value <= 0) return
      // This is only a text bridge for embedded translation. Media3/ass-media still renders the
      // original cue through PlayerView/libass; no cue is converted or re-rendered here.
      _subtitleCueText.value = cueGroup.cues
        .mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotBlank) }
        .joinToString("\n")
    }
    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
      val elapsed = preparationStartedAtMs.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it }
      Log.d(logTag, "timeline changed reason=$reason windowCount=${timeline.windowCount} prepareElapsedMs=$elapsed uri=$preparationUri")
    }

    override fun onTracksChanged(tracks: Tracks) {
      val elapsed = preparationStartedAtMs.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it }
      val types = tracks.groups.joinToString(",") { it.type.toString() }
      val selectedText = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        .sumOf { group -> (0 until group.length).count { group.isTrackSelected(it) } }
      Log.d(logTag, "tracks changed groups=${tracks.groups.size} types=$types selectedText=$selectedText prepareElapsedMs=$elapsed uri=$preparationUri")
      tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.forEach { group ->
        (0 until group.length).forEach { index ->
          val format = group.getTrackFormat(index)
          Log.d(logTag, "text track group=${group.mediaTrackGroup.id} index=$index selected=${group.isTrackSelected(index)} mime=${format.sampleMimeType} codecs=${format.codecs} label=${format.label} language=${format.language}")
        }
      }
      restoreSelectedNativeSubtitle(tracks)
      applyPendingExternalSelection()
      autoSelectBestAudioTrack(tracks)
      autoSelectBestSubtitleTrack(tracks)
    }

    override fun onIsLoadingChanged(isLoading: Boolean) {
      val elapsed = preparationStartedAtMs.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it }
      Log.d(logTag, "loading=$isLoading prepareElapsedMs=$elapsed uri=$preparationUri")
    }

    override fun onMetadata(metadata: Metadata) {
      // Media3 emits transient metadata callbacks while the indexed source is replacing the fast
      // source. Do not erase the already-published chapter list when that callback has no chapters.
      metadataEntriesToChapters(metadata).takeIf { it.isNotEmpty() }?.let { metadataChapters = it }
      publishSnapshot()
    }

    override fun onEvents(player: Player, events: Player.Events) {
      if (events.contains(Player.EVENT_TRACKS_CHANGED)) configureSubtitleView()
      if (events.contains(Player.EVENT_TRACKS_CHANGED) ||
        events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
        events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) ||
        events.contains(Player.EVENT_IS_PLAYING_CHANGED) ||
        events.contains(Player.EVENT_PLAYER_ERROR)
      ) {
        publishSnapshot()
      }
    }
  }
  init {
    // Keep Native playback in Android's media-audio focus lifecycle. A reused Media3 player can
    // otherwise continue buffering after a video item while the next music item has no focus.
    player.setAudioAttributes(
      AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build(),
      false, // Delegated to PlayerActivity as single source of truth
    )
    player.setHandleAudioBecomingNoisy(false) // PlayerActivity manages noisyReceiver
    assHandler.init(player)
    startAudioOutputTracking()
    Log.i(
      logTag,
      "Native Media3 configured: stuckBufferingDetectionTimeoutMs=120000, " +
        "offHeapStreamMb=${offHeapStreamCapacityBytes / (1024L * 1024L)}",
    )
    // Large UHD/Dolby Vision files can take a long time to decode an exact frame after a seek.
    // Start at the nearest keyframe so the decoder can resume immediately and refill forward.
    player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
    player.addListener(listener)
    player.addAnalyticsListener(analyticsListener)
  }

  fun attach(view: PlayerView) {
    attachedView?.player = null
    attachedView = view
    view.subtitleView?.withAssSupport(assHandler)
    // SurfaceView is composed in a separate layer and can cover normal sibling Views. Mark it as
    // a media layer so the standalone libass bitmap remains visible above the video surface.
    (view.videoSurfaceView as? SurfaceView)?.setZOrderMediaOverlay(true)
    view.useController = false
    // Do not let a stale portrait measurement stretch native HDR video after rotation.
    view.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
    view.player = player
    configureSubtitleView()
    view.post { if (attachedView === view) configureSubtitleView() }
    startTimelineUpdates()
  }

  /** Re-measure the Media3 surface after the host activity changes orientation. */
  fun refreshAfterConfigurationChange() {
    val view = attachedView ?: return
    view.post {
      if (attachedView !== view) return@post
      view.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
      view.requestLayout()
      view.videoSurfaceView?.requestLayout()
      view.invalidate()
      configureSubtitleView()
    }
  }

  private var autoCropScale: Float = 1f
  private var autoCropActive: Boolean = false

  fun setAutoCropActive(active: Boolean) {
    autoCropActive = active
    val view = attachedView ?: return
    view.post {
      if (attachedView !== view) return@post
      (view.videoSurfaceView as? android.view.SurfaceView)?.let { surface ->
        surface.scaleX = 1f
        surface.scaleY = 1f
      }
      val targetMode = if (active) {
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
      } else {
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
      }
      lastAppliedResizeMode = targetMode
      view.resizeMode = targetMode
      view.requestLayout()
      view.videoSurfaceView?.requestLayout()
    }
  }

  fun setAutoCropScale(scale: Float) {
    autoCropScale = scale
    setAutoCropActive(scale > 1.02f)
  }

  private fun applySurfaceScale() {
    (attachedView?.videoSurfaceView as? android.view.SurfaceView)?.let { surface ->
      surface.scaleX = 1f
      surface.scaleY = 1f
    }
  }

  fun setVideoAspect(aspect: VideoAspect) {
    isManualAspectOverride = true
    val mode = when (aspect) {
      VideoAspect.Fit -> {
        applySurfaceScale()
        if (autoCropActive) {
          androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
          androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
      }
      VideoAspect.Crop -> {
        applySurfaceScale()
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
      }
      VideoAspect.Stretch -> {
        applySurfaceScale()
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
      }
    }
    lastAppliedResizeMode = mode
    attachedView?.post {
      attachedView?.resizeMode = mode
      attachedView?.requestLayout()
    }
  }

  // ==============================================================================
  // INTELLIGENT AUDIO & SUBTITLE SELECTION (PORT OF LUA HEURISTICS)
  // ==============================================================================
  private var hasUserManuallySelectedAudio: Boolean = false
  private var hasUserManuallySelectedSubtitle: Boolean = false
  private var hasAutoSelectedAudioForCurrentItem: Boolean = false
  private var hasAutoSelectedSubtitleForCurrentItem: Boolean = false

  private fun autoSelectBestAudioTrack(tracks: Tracks) {
    if (hasUserManuallySelectedAudio || hasAutoSelectedAudioForCurrentItem) return
    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    if (audioGroups.isEmpty()) return
    hasAutoSelectedAudioForCurrentItem = true

    var bestGroup: Tracks.Group? = null
    var bestTrackIndex = -1
    var highestScore = Int.MIN_VALUE

    for (group in audioGroups) {
      for (i in 0 until group.length) {
        val format = group.getTrackFormat(i)
        val score = scoreAudioTrack(format)
        if (score > highestScore) {
          highestScore = score
          bestGroup = group
          bestTrackIndex = i
        }
      }
    }

    if (bestGroup != null && bestTrackIndex >= 0 && highestScore > -10000) {
      if (!bestGroup.isTrackSelected(bestTrackIndex)) {
        Log.i(logTag, "Auto-selected optimal Lossless/Original audio track: ${bestGroup.getTrackFormat(bestTrackIndex).label} (score=$highestScore)")
        player.trackSelectionParameters = player.trackSelectionParameters
          .buildUpon()
          .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestTrackIndex))
          .build()
      }
    }
  }

  private fun scoreAudioTrack(format: androidx.media3.common.Format): Int {
    var score = 0
    val label = (format.label ?: "").lowercase()
    val mime = (format.sampleMimeType ?: "").lowercase()
    val codecs = (format.codecs ?: "").lowercase()
    val lang = (format.language ?: "").lowercase()

    // Anti-Commentary
    val isCommentary = listOf("commentary", "director", "cast", "track 2", "audio commentary").any { label.contains(it) }
    val isAudioDescription = listOf("descriptive", "adh", "audio description", "visually impaired", "description").any { label.contains(it) }
    if (isCommentary || isAudioDescription) return -50000

    // Anti-Dubbing
    val isDub = listOf("dub", "dubbed", "mvo", "dvo", "avo", "закадровый", "дубляж", "синхронный", "voiceover", "voice-over").any { label.contains(it) }
    if (isDub) return -30000

    // Codec hierarchy (with FfmpegAudioRenderer PREFERRED, TrueHD and DTS are 100% decoded in software by libffmpegJNI)
    when {
      // Lossless Master Audio (FraMeSToR TrueHD Atmos & DTS-HD MA)
      mime.contains("true-hd") || codecs.contains("truehd") || label.contains("truehd") -> score += 10000
      mime.contains("dts.hd") || codecs.contains("dts-hd") || label.contains("dts-hd") || label.contains("dts:x") -> score += 9000
      mime.contains("flac") || mime.contains("raw") || label.contains("lpcm") || label.contains("pcm") -> score += 8000
      mime.contains("eac3") || codecs.contains("ec-3") || label.contains("ddp") || label.contains("e-ac3") || label.contains("atmos") -> score += 7000
      mime.contains("dts") -> score += 6000
      mime.contains("ac3") || codecs.contains("ac-3") || label.contains("ac3") || label.contains("dolby digital") -> score += 5000
      mime.contains("opus") -> score += 4000
      mime.contains("mp4a") || mime.contains("aac") -> score += 3000
    }

    // Channel count bonus (multichannel audio downmixed cleanly by AudioFlinger)
    score += (format.channelCount.coerceIn(1, 8)) * 100

    // Original/Theatrical mix bonus
    if (label.contains("original") || label.contains("theatrical") || label.contains("cinema")) {
      score += 1500
    }

    // English / Original language preference
    if (lang in setOf("eng", "en") || label.contains("english") || label.contains("eng")) {
      score += 1000
    }

    return score
  }

  private fun autoSelectBestSubtitleTrack(tracks: Tracks) {
    if (hasUserManuallySelectedSubtitle || hasAutoSelectedSubtitleForCurrentItem ||
        pendingExternalSelectionId != null || hasIntentExplicitSubtitleSelection) return
    if (!subtitlesPreferences.autoEnableSubtitles.get()) {
      hasAutoSelectedSubtitleForCurrentItem = true
      selectedNativeSubtitleKey = null
      player.trackSelectionParameters = player.trackSelectionParameters
        .buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .build()
      publishSnapshot()
      return
    }
    val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
    if (textGroups.isEmpty()) return
    hasAutoSelectedSubtitleForCurrentItem = true

    val preferredLangs =
      subtitlesPreferences.preferredLanguages.get()
        .split(",")
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }

    var bestGroup: Tracks.Group? = null
    var bestTrackIndex = -1
    var highestScore = Int.MIN_VALUE

    for (group in textGroups) {
      for (i in 0 until group.length) {
        val format = group.getTrackFormat(i)
        val score = scoreSubtitleTrack(format, group, preferredLangs)
        if (score > highestScore) {
          highestScore = score
          bestGroup = group
          bestTrackIndex = i
        }
      }
    }

    if (bestGroup != null && bestTrackIndex >= 0 && highestScore > -10000) {
      if (!bestGroup.isTrackSelected(bestTrackIndex)) {
        Log.i(logTag, "Auto-selected optimal subtitle track: ${bestGroup.getTrackFormat(bestTrackIndex).label} (score=$highestScore)")
        selectedNativeSubtitleKey = tracks.groups.indexOf(bestGroup) to bestTrackIndex
        player.trackSelectionParameters = player.trackSelectionParameters
          .buildUpon()
          .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
          .clearOverridesOfType(C.TRACK_TYPE_TEXT)
          .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestTrackIndex))
          .build()
        publishSnapshot()
      }
    }
  }

  private fun languageAliases(code: String): Set<String> =
    when (code.lowercase().substringBefore('-').substringBefore('_')) {
      "en", "eng", "enm", "english" -> setOf("en", "eng", "enm", "english")
      "id", "ind", "in", "indonesian", "bahasa" -> setOf("id", "ind", "in", "indonesian", "bahasa")
      "ja", "jpn", "jp", "japanese" -> setOf("ja", "jpn", "jp", "japanese")
      "es", "spa", "spanish" -> setOf("es", "spa", "spanish")
      "fr", "fra", "fre", "french" -> setOf("fr", "fra", "fre", "french")
      "de", "deu", "ger", "german" -> setOf("de", "deu", "ger", "german")
      "pt", "por", "portuguese" -> setOf("pt", "por", "portuguese")
      "ru", "rus", "russian" -> setOf("ru", "rus", "russian")
      "zh", "zho", "chi", "chs", "cht", "chinese" -> setOf("zh", "zho", "chi", "chs", "cht", "chinese")
      "ar", "ara", "arabic" -> setOf("ar", "ara", "arabic")
      "ko", "kor", "korean" -> setOf("ko", "kor", "korean")
      "hi", "hin", "hindi" -> setOf("hi", "hin", "hindi")
      else -> setOf(code.lowercase())
    }

  private fun scoreSubtitleTrack(
    format: androidx.media3.common.Format,
    group: Tracks.Group? = null,
    preferredLangs: List<String> = emptyList(),
  ): Int {
    var score = 0
    val label = (format.label ?: "").lowercase()
    val mime = (format.sampleMimeType ?: "").lowercase()
    val codecs = (format.codecs ?: "").lowercase()
    val containerMime = (format.containerMimeType ?: "").lowercase()
    val lang = (format.language ?: "").lowercase()
    val combinedType = "$mime $codecs $containerMime $label"

    // External tracks (from Stremio or downloaded) get top priority when matching preferences
    val isExternal = group?.mediaTrackGroup?.id?.startsWith("external:") == true ||
      format.id?.startsWith("external:") == true ||
      activeSubtitleUris.containsKey(group?.mediaTrackGroup?.id) ||
      activeSubtitleUris.containsKey(format.id)

    if (preferredLangs.isNotEmpty()) {
      val langBase = lang.substringBefore('-').substringBefore('_')
      val labelTokens = label.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toSet()
      val matchedIdx =
        preferredLangs.indexOfFirst { pref ->
          val aliases = languageAliases(pref)
          (lang.isNotBlank() && (lang == pref || langBase in aliases)) ||
            aliases.any { it in labelTokens }
        }
      if (matchedIdx >= 0) {
        score += 5000 - (matchedIdx.coerceAtMost(9) * 500)
      } else if (!(isExternal && lang.isBlank())) {
        return -50000
      }
    } else {
      val isEnglish = lang in setOf("eng", "en", "enm") ||
                      listOf("english", "eng", "inglés", "ingles", "anglais").any { label.contains(it) } ||
                      (isExternal && lang.isBlank())
      if (!isEnglish) return -50000
    }

    if (isExternal) {
      score += 20000
    }

    // Anti-Commentary
    if (listOf("commentary", "director", "cast").any { label.contains(it) }) return -40000

    // SDH penalty (prefer clean dialogue)
    val isSdh = listOf("sdh", "hearing impaired", "hoh", "deaf").any { label.contains(it) }
    if (isSdh) score -= 3000

    // Forced subtitle handling
    val isForced = listOf("forced", "forzato", "forzati").any { label.contains(it) }
    if (isForced) score -= 10000

    // Format hierarchy: PGS (Original Remux Disc Master) is top priority
    when {
      combinedType.contains("pgs") || combinedType.contains("hdmv") -> score += 15000
      combinedType.contains("ssa") || combinedType.contains("ass") -> score += 6000
      combinedType.contains("subrip") || combinedType.contains("srt") -> score += 5000
      combinedType.contains("vtt") -> score += 4000
    }

    if (listOf("full", "dialog", "dialogue").any { label.contains(it) }) score += 800
    if ((format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) score += 200

    return score
  }


  fun setZoom(zoom: Float) {
    val scale = 2f.pow(zoom.coerceIn(-1f, 3f))
    attachedView?.scaleX = scale
    attachedView?.scaleY = scale
  }

  fun setPan(x: Float, y: Float) {
    attachedView?.translationX = x
    attachedView?.translationY = y
  }

  fun setSubtitleScale(scale: Float) {
    subtitleScale = scale.coerceIn(0.1f, 5f)
    loopHandler.removeCallbacks(subtitleViewRunnable)
    configureSubtitleView()
  }

  fun setSubtitlePosition(position: Int) {
    subtitlePosition = position.coerceIn(0, 150)
    loopHandler.removeCallbacks(subtitleViewRunnable)
    configureSubtitleView()
  }

  /** Hide/show subtitle presentation only; keep the selected Media3 text track active. */
  fun setSubtitlePresentationVisible(visible: Boolean) {
    subtitlePresentationVisible = visible
    attachedView?.subtitleView?.visibility = if (visible) View.VISIBLE else View.GONE
  }

  fun createSubtitleConfiguration(
    uri: Uri,
    select: Boolean = false,
    label: String? = null,
    language: String? = null,
  ): MediaItem.SubtitleConfiguration {
    val mimeType = when (subtitleExtension(uri)) {
      "srt" -> "application/x-subrip"
      "vtt" -> "text/vtt"
      "ass", "ssa" -> "text/x-ssa"
      else -> "text/plain"
    }
    val configId = "external:$uri"
    activeSubtitleUris[configId] = uri.toString()
    activeSubtitleUris[uri.toString()] = uri.toString()
    if (!label.isNullOrBlank()) {
      activeSubtitleLabels[label] = uri.toString()
    }
    return MediaItem.SubtitleConfiguration.Builder(uri)
      .setId(configId)
      .setLabel(label ?: configId)
      .setMimeType(mimeType)
      .apply {
        if (!language.isNullOrBlank()) setLanguage(language)
      }
      .setSelectionFlags(if (select) C.SELECTION_FLAG_DEFAULT else 0)
      .build()
  }

  fun addExternalSubtitle(uri: Uri, select: Boolean): Boolean {
    val current = player.currentMediaItem ?: return false
    val localConfiguration = current.localConfiguration ?: return false
    val configuration = createSubtitleConfiguration(uri, select)
    if (localConfiguration.subtitleConfigurations.any { it.id == configuration.id }) {
      if (select) {
        pendingExternalSelectionId = configuration.id
        pendingExternalSelectionLabel = configuration.label
        loopHandler.post { applyPendingExternalSelection() }
      }
      return true
    }
    val wasPlaying = player.playWhenReady && player.playbackState != Player.STATE_ENDED
    val positionMs = player.currentPosition.coerceAtLeast(0L)
    // Keep the original MediaItem (headers, DRM, metadata and stream identity) intact. Rebuilding
    // from only current.uri makes downloaded online subtitles fail on authenticated/network media.
    val updated = current.buildUpon()
      .setSubtitleConfigurations(localConfiguration.subtitleConfigurations + configuration)
      .build()
    player.setMediaItem(updated, positionMs)
    player.prepare()
    player.playWhenReady = wasPlaying
    if (select) {
      pendingExternalSelectionId = configuration.id
      pendingExternalSelectionLabel = configuration.label
      loopHandler.post { applyPendingExternalSelection() }
    }
    return true
  }

  fun toggleExternalSubtitle(uri: Uri): Boolean? {
    val id = "external:$uri"
    val uriStr = uri.toString()
    val match = player.currentTracks.groups
      .asSequence()
      .filter { it.type == C.TRACK_TYPE_TEXT }
      .flatMap { group ->
        (0 until group.length).asSequence().map { group to it }
      }
      .firstOrNull { (group, index) ->
        val format = group.getTrackFormat(index)
        val groupId = group.mediaTrackGroup.id
        val formatId = format.id
        val formatLabel = format.label
        groupId == id ||
          groupId == uriStr ||
          groupId.startsWith(id) ||
          formatId == id ||
          formatId == uriStr ||
          formatLabel == id ||
          formatLabel == uriStr ||
          activeSubtitleUris[groupId] == uriStr ||
          formatId?.let { activeSubtitleUris[it] == uriStr } == true ||
          formatLabel?.let { activeSubtitleLabels[it] == uriStr } == true
      }
      ?: return null
    val group = match.first
    val trackIndex = match.second
    val enabled = !group.isTrackSelected(trackIndex)
    val builder = player.trackSelectionParameters.buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
    if (enabled) {
      builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
      selectedNativeSubtitleKey = player.currentTracks.groups.indexOf(group) to trackIndex
    } else {
      selectedNativeSubtitleKey = null
      val fallback = player.currentTracks.groups
        .asSequence()
        .filter { it.type == C.TRACK_TYPE_TEXT }
        .flatMap { candidate -> (0 until candidate.length).asSequence().map { candidate to it } }
        .firstOrNull { (candidate, index) ->
          candidate !== group &&
            !candidate.mediaTrackGroup.id.startsWith("external:") &&
            !activeSubtitleUris.containsKey(candidate.mediaTrackGroup.id) &&
            !candidate.getTrackFormat(index).id.orEmpty().startsWith("external:")
        }
      if (fallback != null) {
        builder.setOverrideForType(TrackSelectionOverride(fallback.first.mediaTrackGroup, fallback.second))
        selectedNativeSubtitleKey = player.currentTracks.groups.indexOf(fallback.first) to fallback.second
      } else {
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
      }
    }
    player.trackSelectionParameters = builder.build()
    publishSnapshot()
    return enabled
  }

  private fun applyPendingExternalSelection() {
    val id = pendingExternalSelectionId ?: return
    val wantedLabel = pendingExternalSelectionLabel
    val idWithoutPrefix = id.removePrefix("external:")
    val match = player.currentTracks.groups
      .asSequence()
      .filter { it.type == C.TRACK_TYPE_TEXT }
      .flatMap { group -> (0 until group.length).asSequence().map { group to it } }
      .firstOrNull { (group, index) ->
        val format = group.getTrackFormat(index)
        val groupId = group.mediaTrackGroup.id
        val formatId = format.id
        val formatLabel = format.label
        groupId == id ||
          groupId == idWithoutPrefix ||
          groupId.startsWith(id) ||
          formatId == id ||
          formatId == idWithoutPrefix ||
          formatLabel == id ||
          formatLabel == idWithoutPrefix ||
          (wantedLabel != null && formatLabel == wantedLabel) ||
          activeSubtitleUris[groupId] == idWithoutPrefix ||
          formatId?.let { activeSubtitleUris[it] == idWithoutPrefix } == true ||
          (wantedLabel != null && formatLabel?.let { activeSubtitleLabels[it] == idWithoutPrefix } == true)
      }
      ?: return
    player.trackSelectionParameters = player.trackSelectionParameters
      .buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
      .build()
    selectedNativeSubtitleKey = player.currentTracks.groups.indexOf(match.first) to match.second
    hasAutoSelectedSubtitleForCurrentItem = true
    pendingExternalSelectionId = null
    pendingExternalSelectionLabel = null
    publishSnapshot()
  }

  private fun subtitleSelectionFor(group: Tracks.Group, trackIndex: Int): NativeSubtitleSelection {
    val format = group.getTrackFormat(trackIndex)
    return NativeSubtitleSelection(
      groupId = group.mediaTrackGroup.id,
      formatId = format.id,
      label = format.label,
      language = format.language,
      mimeType = format.sampleMimeType,
      codecs = format.codecs,
    )
  }

  /** Rebind an explicit user choice if Media3 replaces its TrackGroup after preparation. */
  private fun restoreSelectedNativeSubtitle(tracks: Tracks) {
    val wanted = selectedNativeSubtitleSelection ?: return
    if (restoringNativeSubtitleSelection) return
    val match = tracks.groups
      .asSequence()
      .filter { it.type == C.TRACK_TYPE_TEXT }
      .flatMap { group -> (0 until group.length).asSequence().map { group to it } }
      .firstOrNull { (group, index) ->
        val candidate = subtitleSelectionFor(group, index)
        val stableIdMatches = wanted.formatId != null && wanted.formatId == candidate.formatId
        val descriptiveFieldsMatch =
          wanted.label == candidate.label &&
            wanted.language == candidate.language &&
            wanted.mimeType == candidate.mimeType &&
            wanted.codecs == candidate.codecs
        (wanted.groupId == candidate.groupId && descriptiveFieldsMatch) ||
          stableIdMatches || descriptiveFieldsMatch
      }
      ?: return
    if (match.first.isTrackSelected(match.second)) {
      selectedNativeSubtitleKey = tracks.groups.indexOf(match.first) to match.second
      return
    }
    restoringNativeSubtitleSelection = true
    try {
      player.trackSelectionParameters = player.trackSelectionParameters
        .buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
        .build()
      selectedNativeSubtitleKey = tracks.groups.indexOf(match.first) to match.second
      Log.d(logTag, "Restored selected native subtitle after track-group refresh index=${match.second}")
    } finally {
      restoringNativeSubtitleSelection = false
    }
  }

  /** Content-provider URIs can hide the actual downloaded filename in their last path segment. */
  private fun disableNativeTextTracks() {
    player.trackSelectionParameters = player.trackSelectionParameters
      .buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .build()
    publishSnapshot()
  }

  private fun subtitleExtension(uri: Uri): String {
    val uriName = Uri.decode(uri.lastPathSegment.orEmpty())
    val providerName =
      if (uri.scheme == "content") {
        runCatching {
          appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
              val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
              if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        }.getOrNull().orEmpty()
      } else {
        ""
      }
    return listOf(providerName, uriName)
      .firstOrNull { it.substringAfterLast('.', "").lowercase() in setOf("srt", "vtt", "ass", "ssa", "sub") }
      ?.substringAfterLast('.', "")
      ?.lowercase()
      .orEmpty()
  }

  fun setSubtitleStyle(
    textColor: Int,
    backgroundColor: Int,
    borderColor: Int,
    borderSize: Int,
    fontSize: Int,
    fontFamily: String? = null,
    bold: Boolean = false,
    italic: Boolean = false,
  ) {
    subtitleFontSize = fontSize.coerceIn(8, 160)
    subtitleFontFamily = fontFamily?.takeIf { it.isNotBlank() } ?: "sans-serif"
    subtitleBold = bold
    subtitleItalic = italic
    subtitleTextColor = textColor
    subtitleBorderColor = borderColor
    subtitleBackgroundColor = backgroundColor
    subtitleBorderSize = borderSize.coerceAtLeast(0)
    val typefaceStyle = when {
      bold && italic -> android.graphics.Typeface.BOLD_ITALIC
      bold -> android.graphics.Typeface.BOLD
      italic -> android.graphics.Typeface.ITALIC
      else -> android.graphics.Typeface.NORMAL
    }
    val requestedFamily = fontFamily?.takeIf { it.isNotBlank() }
    val customTypeface =
      requestedFamily?.let { name ->
        val fontsDir = File(appContext.filesDir, "fonts")
        val match =
          fontsDir.listFiles()?.firstOrNull { file ->
            file.isFile &&
              (file.extension.equals("ttf", ignoreCase = true) || file.extension.equals("otf", ignoreCase = true)) &&
              (file.nameWithoutExtension.equals(name, ignoreCase = true) || file.name.equals(name, ignoreCase = true))
          }
        match?.let { file ->
          runCatching {
            val base = android.graphics.Typeface.createFromFile(file)
            android.graphics.Typeface.create(base, typefaceStyle)
          }.getOrNull()
        }
      }
    val resolvedTypeface = customTypeface ?: android.graphics.Typeface.create(requestedFamily, typefaceStyle)
    subtitleStyle = CaptionStyleCompat(
      textColor,
      backgroundColor,
      android.graphics.Color.TRANSPARENT,
      CaptionStyleCompat.EDGE_TYPE_OUTLINE,
      borderColor,
      resolvedTypeface,
    )
    loopHandler.removeCallbacks(subtitleStyleRunnable)
    loopHandler.removeCallbacks(subtitleViewRunnable)
    configureSubtitleView()
  }

  private fun scheduleSubtitleViewConfiguration() {
    loopHandler.removeCallbacks(subtitleViewRunnable)
    loopHandler.postDelayed(subtitleViewRunnable, 40L)
  }

  private fun configureSubtitleView() {
    val view = attachedView ?: return
    view.subtitleView?.apply {
      // ass-media installs its ASS overlay inside this subtitle view. Keep the parent visible;
      // normal SRT/WebVTT cues continue to use the same Media3 view.
      visibility = if (subtitlePresentationVisible) View.VISIBLE else View.GONE
      setStyle(subtitleStyle)
      // Set base text fractional size from font size preference
      setFractionalTextSize((subtitleFontSize / 1000f).coerceIn(0.01f, 0.16f))
      pivotX = width / 2f
      pivotY = height.toFloat()
      scaleX = subtitleScale
      scaleY = subtitleScale
      translationY = ((subtitlePosition - 100) / 100f * height * 0.5f)
        .coerceIn(-height * 0.5f, height * 0.5f)
      setBottomPaddingFraction(0f)
    }
  }

  private fun isAssFormat(format: androidx.media3.common.Format): Boolean {
    val mime = format.sampleMimeType?.lowercase() ?: return false
    val codecs = format.codecs?.lowercase() ?: ""
    return mime.contains("ssa") || mime.contains("ass") || codecs.contains("ssa") || codecs.contains("ass")
  }

  fun play(
    uri: Uri,
    startPositionMs: Long = 0L,
    autoplay: Boolean = true,
    headers: Map<String, String> = emptyMap(),
    mimeType: String? = null,
    sourceUri: Uri? = null,
    sourceHint: String = "",
    subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
    hasExplicitSubtitleSelection: Boolean = false,
  ) {
    _hasRenderedFirstFrame.value = false
    endedUri = null
    hasAutoSelectedAudioForCurrentItem = false
    hasAutoSelectedSubtitleForCurrentItem = false
    hasUserManuallySelectedAudio = false
    hasUserManuallySelectedSubtitle = false
    this.hasIntentExplicitSubtitleSelection = hasExplicitSubtitleSelection
    lastKnownDurationMs = 0L
    loopHandler.removeCallbacks(seekRunnable)
    pendingSeekPositionMs = null
    selectedNativeSubtitleKey = null
    if (startPositionMs > 0L) {
      lastKnownPositionMs = startPositionMs
      pendingInitialSeekPositionMs = startPositionMs
      pendingSeekDisplayPositionMs = startPositionMs
    } else {
      lastKnownPositionMs = 0L
      pendingInitialSeekPositionMs = null
      pendingSeekDisplayPositionMs = null
    }
    videoDecoderName = null
    audioDecoderName = null
    // The player instance survives item changes; reset any ducked/zero output level before the
    // first audio-only item after a video transition.
    player.volume = 1f
    setSubtitlePresentationVisible(true)
    activeSubtitleUris.clear()
    activeSubtitleLabels.clear()
    subtitleConfigurations.forEach { config ->
      config.id?.let { activeSubtitleUris[it] = config.uri.toString() }
      activeSubtitleUris[config.uri.toString()] = config.uri.toString()
      config.label?.takeIf { it.isNotBlank() }?.let { activeSubtitleLabels[it] = config.uri.toString() }
    }
    val defaultSub = subtitleConfigurations.firstOrNull {
      (it.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
    }
    pendingExternalSelectionId = defaultSub?.id
    pendingExternalSelectionLabel = defaultSub?.label
    selectedNativeSubtitleSelection = null
    externalAssEnabled.clear()
    // Uri.parse("/storage/...") has no scheme. Make local paths explicit so Media3 selects
    // FileDataSource instead of treating the original MediaStore URI as the playable source.
    val mediaUri =
      if (uri.scheme.isNullOrBlank() && uri.path?.startsWith("/") == true) {
        Uri.fromFile(File(uri.path!!))
      } else {
        uri
      }
    Log.d(logTag, "play uri=$mediaUri source=$sourceUri hint=$sourceHint positionMs=$startPositionMs autoplay=$autoplay")
    lastAppliedResizeMode = null
    lastAppliedSegmentIndex = -1
    isManualAspectOverride = false
    aspectMapJob?.cancel()
    val aspectRequestId = ++aspectMapRequestId
    activeAspectSegments = emptyList()
    aspectMapJob = engineScope.launch(Dispatchers.IO) {
      val segments = findAspectMapForUri(mediaUri, sourceHint, sourceUri)
      if (segments.isEmpty()) return@launch
      withContext(Dispatchers.Main) {
        if (aspectRequestId != aspectMapRequestId) return@withContext
        activeAspectSegments = segments
        if (lastAppliedResizeMode == null && !isManualAspectOverride) {
          val currentPos = player.currentPosition.coerceAtLeast(startPositionMs)
          val initialIndex = segments.indexOfFirst { currentPos in it.startMs..it.endMs }
          if (initialIndex != -1) {
            lastAppliedSegmentIndex = initialIndex
            val initialActive = segments[initialIndex]
            val initialMode = if (initialActive.ratio < 2.0f) {
              androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            } else {
              androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            lastAppliedResizeMode = initialMode
            attachedView?.post {
              attachedView?.resizeMode = initialMode
              attachedView?.requestLayout()
            }
          }
        }
      }
    }
    attachedView?.let { view ->
      view.scaleX = 1f
      view.scaleY = 1f
      view.translationX = 0f
      view.translationY = 0f
    }
    (attachedView?.videoSurfaceView as? android.view.SurfaceView)?.let { surface ->
      surface.scaleX = 1f
      surface.scaleY = 1f
    }
    pendingAudioRouteRestoreRunnable?.let {
      loopHandler.removeCallbacks(it)
      pendingAudioRouteRestoreRunnable = null
    }
    val resetParamsBase = preRenegotiationTrackParams ?: player.trackSelectionParameters
    preRenegotiationTrackParams = null
    player.trackSelectionParameters = resetParamsBase
      .buildUpon()
      .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
      .build()
    player.stop()
    player.clearMediaItems()
    offHeapSessionManager.releaseAll()
    readAheadHttpDataSourceFactory.setDefaultRequestProperties(headers, mediaUri)
    val mediaItem =
      MediaItem.Builder()
        .setUri(mediaUri)
        .apply {
          // Database/network metadata may contain broad values such as video/*; passing those
          // to Media3 prevents extractor sniffing and makes otherwise valid MP4/WebM sources fail.
          val declaredMime = mimeType
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("application/octet-stream", true) && !it.endsWith("/*") }
          (declaredMime ?: nativeContainerMimeType(mediaUri) ?: sourceUri?.let(::nativeContainerMimeType))
            ?.let(::setMimeType)
          if (subtitleConfigurations.isNotEmpty()) {
            setSubtitleConfigurations(subtitleConfigurations)
          }
        }
        .build()
    Log.i(logTag, "ass-media extractor enabled uri=$mediaUri")
    Log.d(logTag, "Media3 MediaItem uri=${mediaItem.localConfiguration?.uri} scheme=${mediaUri.scheme}")
    preparationStartedAtMs = SystemClock.elapsedRealtime()
    preparationUri = mediaItem.localConfiguration?.uri
    sourceSizeBytes = resolveLocalSize(mediaUri)
    metadataChapters = emptyList()
    Log.d(logTag, "prepare begin uri=$preparationUri")
    player.setMediaItem(mediaItem, startPositionMs.coerceAtLeast(0L))
    // The PlayerView is attached once during Activity creation. Preparing immediately here is
    // required for local HDR files; deferring this through View.post can leave Media3 in BUFFERING
    // without ever starting the local data pipeline on Xiaomi devices.
    player.prepare()
    Log.d(logTag, "prepare returned elapsedMs=${SystemClock.elapsedRealtime() - preparationStartedAtMs} uri=$preparationUri")
    player.playWhenReady = autoplay
    publishSnapshot()
    startTimelineUpdates()
  }

  private fun nativeContainerMimeType(uri: Uri): String? =
    when (uri.getQueryParameter("format")?.lowercase() ?: uri.path?.substringAfterLast('.', "")?.lowercase()) {
      "mkv", "mka" -> "video/x-matroska"
      "ts", "m2ts", "mts" -> "video/mp2t"
      "mp4", "m4v" -> "video/mp4"
      "webm" -> "video/webm"
      "mov", "qt" -> "video/quicktime"
      "3gp", "3g2" -> "video/3gpp"
      "avi" -> "video/avi"
      "flv" -> "video/x-flv"
      "mpeg", "mpg" -> "video/mpeg"
      "ogv" -> "video/ogg"
      "m3u8" -> "application/x-mpegURL"
      "mpd" -> "application/dash+xml"
      else -> null
    }

  private fun resolveLocalSize(uri: Uri): Long {
    if (uri.scheme.equals("file", true)) return File(uri.path.orEmpty()).length()
    if (uri.scheme.equals("content", true)) {
      return runCatching {
        appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
      }.getOrNull()?.takeIf { it > 0L } ?: 0L
    }
    return 0L
  }

  fun setPlaying(playing: Boolean) {
    if (playing) {
      if (player.playbackState == Player.STATE_ENDED) endedUri = null
      player.volume = 1f
      player.play()
    } else {
      player.pause()
    }
    publishSnapshot()
    startTimelineUpdates()
  }

  /** The app queue owns repeat semantics because Native loads one queue item at a time. */
  fun setRepeatMode(repeatMode: RepeatMode) {
    // Do not let Media3 repeat its single MediaItem. PlayerActivity advances the app queue for ALL
    // and restarts the current item for ONE, matching the libmpv queue behavior.
    player.repeatMode = Player.REPEAT_MODE_OFF
  }

  fun seekTo(positionMs: Long) {
    pendingInitialSeekPositionMs = null
    pendingSeekPositionMs = positionMs.coerceAtLeast(0L)
    loopHandler.removeCallbacks(seekRunnable)
    loopHandler.postDelayed(seekRunnable, 120L)
    // Seek controls must not enumerate every subtitle/audio metadata entry on the UI thread.
    publishPlaybackSnapshot()
    startTimelineUpdates()
  }

  fun seekBy(offsetMs: Long) {
    pendingInitialSeekPositionMs = null
    val basePositionMs =
      pendingSeekPositionMs
        ?: pendingSeekDisplayPositionMs
        ?: player.currentPosition.takeIf { it > 0L }
        ?: lastKnownPositionMs
    pendingSeekPositionMs = (basePositionMs + offsetMs).coerceAtLeast(0L)
    loopHandler.removeCallbacks(seekRunnable)
    loopHandler.postDelayed(seekRunnable, 120L)
    // Keep repeated seek-bar updates lightweight; the track/metadata snapshot is unchanged.
    publishPlaybackSnapshot()
    startTimelineUpdates()
  }

  fun setLoopA(positionSeconds: Double?) {
    loopASeconds = positionSeconds?.coerceAtLeast(0.0)
    restartLoopMonitor()
  }

  fun setLoopB(positionSeconds: Double?) {
    loopBSeconds = positionSeconds?.coerceAtLeast(0.0)
    restartLoopMonitor()
  }

  fun clearLoop() {
    loopASeconds = null
    loopBSeconds = null
    loopHandler.removeCallbacks(loopRunnable)
  }

  private fun restartLoopMonitor() {
    loopHandler.removeCallbacks(loopRunnable)
    if (loopASeconds != null && loopBSeconds != null) loopHandler.post(loopRunnable)
  }

  fun setSpeed(speed: Float, pitchCorrection: Boolean = true) {
    // Keep Native aligned with the shared speed sheet and ViewModel, both of which support up to
    // 8x. The old 4x clamp made the 4x-8x presets appear selectable but silently ineffective.
    val clampedSpeed = speed.coerceIn(0.25f, 8f)
    player.setPlaybackParameters(
      PlaybackParameters(clampedSpeed, if (pitchCorrection) 1f else clampedSpeed),
    )
    publishSnapshot()
  }

  fun selectTrack(track: NativeTrack) {
    if (track.type == C.TRACK_TYPE_AUDIO) {
      hasUserManuallySelectedAudio = true
      val group = player.currentTracks.groups.getOrNull(track.groupIndex) ?: return
      if (group.type != track.type || track.trackIndex !in 0 until group.length) return
      val override = TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex)
      player.trackSelectionParameters = player.trackSelectionParameters
        .buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
        .setOverrideForType(override)
        .build()
      publishSnapshot()
    } else if (track.type == C.TRACK_TYPE_TEXT) {
      selectSubtitleTrack(track.groupIndex, track.trackIndex)
    }
  }

  /**
   * Toggle an embedded subtitle using the current Media3 track state.
   *
   * The UI snapshot is asynchronous and can still contain the previous selected flag when a
   * track-change callback arrives. Making the enable/disable decision from currentTracks avoids
   * turning subtitles off immediately after selecting another track.
   */
  fun toggleSubtitle(track: NativeTrack) {
    val group = player.currentTracks.groups.getOrNull(track.groupIndex) ?: return
    if (group.type != C.TRACK_TYPE_TEXT || track.trackIndex !in 0 until group.length) return
    val isCurrentlySelected = if (selectedNativeSubtitleKey != null) {
      selectedNativeSubtitleKey == (track.groupIndex to track.trackIndex)
    } else {
      group.isTrackSelected(track.trackIndex)
    }
    if (isCurrentlySelected) {
      disableSubtitles()
    } else {
      selectSubtitleTrack(track.groupIndex, track.trackIndex)
    }
  }

  fun selectAudioTrack(group: Tracks.Group, trackIndex: Int) {
    hasUserManuallySelectedAudio = true
    player.trackSelectionParameters = player.trackSelectionParameters
      .buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
      .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
      .build()
    publishSnapshot()
  }

  fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) {
    hasUserManuallySelectedSubtitle = true
    val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return
    if (group.type != C.TRACK_TYPE_TEXT) return
    if (trackIndex !in 0 until group.length) return
    selectedNativeSubtitleSelection = subtitleSelectionFor(group, trackIndex)
    selectedNativeSubtitleKey = groupIndex to trackIndex
    player.trackSelectionParameters = player.trackSelectionParameters
      .buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
      .build()
    Log.i(logTag, "subtitle selection enabled group=${group.mediaTrackGroup.id} requested=$trackIndex")
    publishSnapshot()
  }


  // ==============================================================================
  // ASPECT MAP JSON LOADER (FOR SHIFTING RATIO FILMS LIKE NOLAN / IMAX)
  // ==============================================================================
  private var aspectMapJob: Job? = null
  private var aspectMapRequestId: Long = 0L

  private fun findAspectMapForUri(mediaUri: Uri, sourceHint: String = "", sourceUri: Uri? = null): List<AspectTimeSegment> {
    val candidateNames = mutableListOf<String>()

    fun extractDisplayName(u: Uri?): String? {
      if (u == null) return null
      if (u.scheme == "content") {
        return runCatching {
          appContext.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
          }
        }.getOrNull()
      }
      return u.lastPathSegment
    }

    if (sourceHint.isNotBlank()) candidateNames.add(sourceHint)
    extractDisplayName(mediaUri)?.let { candidateNames.add(it) }
    extractDisplayName(sourceUri)?.let { candidateNames.add(it) }
    mediaUri.path?.let { candidateNames.add(it) }
    mediaUri.lastPathSegment?.let { candidateNames.add(it) }
    sourceUri?.path?.let { candidateNames.add(it) }
    sourceUri?.lastPathSegment?.let { candidateNames.add(it) }

    val cleanCandidates = candidateNames.map {
      Uri.decode(it).lowercase().replace("[._\\-\\s]+".toRegex(), " ").trim()
    }.filter { it.isNotBlank() }

    Log.i(logTag, "Aspect map search candidates: $cleanCandidates")

    val candidateDirs = listOf(
      File("/storage/emulated/0/Research/aspect_maps"),
      File("/storage/emulated/0/aspect_maps"),
      File("/storage/emulated/0/Movies/aspect_maps"),
      File("/storage/emulated/0/Download/aspect_maps"),
      File("/storage/emulated/0/Documents/aspect_maps")
    )

    for (dir in candidateDirs) {
      if (dir.exists() && dir.isDirectory) {
        val jsonFiles = dir.listFiles { f -> f.extension.equals("json", ignoreCase = true) } ?: continue
        for (file in jsonFiles) {
          val stem = file.nameWithoutExtension.lowercase().replace("[._\\-\\s]+".toRegex(), " ").trim()
          val isMatch = cleanCandidates.any { candidate ->
            candidate.contains(stem) || (stem.length >= 5 && stem.contains(candidate.take(12)))
          }
          if (isMatch) {
            Log.i(logTag, "Matched aspect map file: ${file.absolutePath} for candidates: $cleanCandidates")
            return parseAspectMapJson(file)
          }
        }
      }
    }
    Log.w(logTag, "No matching aspect map found for: $cleanCandidates")
    return emptyList()
  }

  private fun parseAspectMapJson(file: File): List<AspectTimeSegment> {
    return runCatching {
      val text = file.readText()
      val array = JSONArray(text)
      val list = mutableListOf<AspectTimeSegment>()
      for (i in 0 until array.length()) {
        val obj = array.getJSONObject(i)
        val start = if (obj.has("startMs")) obj.getLong("startMs") else (obj.optDouble("start", 0.0) * 1000.0).toLong()
        val end = if (obj.has("endMs")) obj.getLong("endMs") else (obj.optDouble("end", 0.0) * 1000.0).toLong()
        val ratio = obj.optDouble("ratio", 2.39).toFloat()
        if (end > start) {
          list.add(AspectTimeSegment(start, end, ratio))
        }
      }
      Log.i(logTag, "Loaded external aspect map from ${file.name} with ${list.size} cues")
      list
    }.onFailure {
      Log.e(logTag, "Failed to parse aspect map JSON: ${it.message}")
    }.getOrDefault(emptyList())
  }

  fun disableSubtitles() {
    hasUserManuallySelectedSubtitle = true
    selectedNativeSubtitleKey = null
    selectedNativeSubtitleSelection = null
    player.trackSelectionParameters = player.trackSelectionParameters
      .buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .build()
    publishSnapshot()
  }

  private fun isAssFormat(mime: String?, codecs: String?): Boolean {
    val value = "${mime.orEmpty()} ${codecs.orEmpty()}".lowercase()
    return value.contains("ass") || value.contains("ssa")
  }

  fun addListener(listener: Player.Listener) = player.addListener(listener)
  fun removeListener(listener: Player.Listener) = player.removeListener(listener)

  fun stop() {
    clearLoop()
    loopHandler.removeCallbacks(timelineRunnable)
    loopHandler.removeCallbacks(seekRunnable)
    pendingAudioRouteRestoreRunnable?.let {
      loopHandler.removeCallbacks(it)
      pendingAudioRouteRestoreRunnable = null
    }
    preRenegotiationTrackParams?.let { params ->
      preRenegotiationTrackParams = null
      runCatching { player.trackSelectionParameters = params }
    }
    pendingSeekPositionMs = null
    pendingSeekDisplayPositionMs = null
    pendingInitialSeekPositionMs = null
    val currentPos = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
    if (currentPos > 0L) lastKnownPositionMs = currentPos
    val currentDur = runCatching { player.duration }.getOrDefault(0L).takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
    if (currentDur > 0L) lastKnownDurationMs = currentDur
    player.stop()
    player.clearMediaItems()
    readAheadHttpDataSourceFactory.setDefaultRequestProperties(emptyMap(), null)
    offHeapSessionManager.releaseAll()
    _subtitleCueText.value = ""
    selectedNativeSubtitleKey = null
    selectedNativeSubtitleSelection = null
    externalAssEnabled.clear()
    _hasRenderedFirstFrame.value = false
    autoCropScale = 1f
    autoCropActive = false
    applySurfaceScale()
    publishSnapshot()
  }

  /**
   * Begins watching the audio route so the crossfeed stage follows the active transducer.
   *
   * Called when Native playback starts. A route change while audio is already running cannot
   * rebuild the audio sink in place, so the processor is retuned for the *next* sink build and
   * the current buffer simply plays out with the previous tuning. This avoids an audible glitch
   * every time a headset is plugged in.
   */
  fun startAudioOutputTracking() {
    dialogueBoostJob?.cancel()
    dialogueBoostJob =
      audioPreferences.dialogueBoost.changes()
        .onEach { boost ->
          registeredAudioProcessor.get()?.let { proc ->
            proc.dialogueBoostGain = boost.gain
            Log.i(logTag, "Dialogue boost changed to: ${boost.name} (gain=${boost.gain})")
          }
        }
        .launchIn(engineScope)

    audioOutputRouter.startObserving(routeObserver)
  }

  fun release() {
    clearLoop()
    aspectMapJob?.cancel()
    aspectMapJob = null
    dialogueBoostJob?.cancel()
    dialogueBoostJob = null
    pendingAudioRouteRestoreRunnable?.let {
      loopHandler.removeCallbacks(it)
      pendingAudioRouteRestoreRunnable = null
    }
    preRenegotiationTrackParams = null
    audioOutputRouter.removeObserver(routeObserver)
    registeredAudioProcessor.set(null)
    loopHandler.removeCallbacksAndMessages(null)
    pendingSeekPositionMs = null
    player.removeAnalyticsListener(analyticsListener)
    player.removeListener(listener)
    attachedView?.player = null
    attachedView = null
    engineScope.cancel()
    assHandler.release()
    player.release()
    offHeapSessionManager.releaseAll()
  }

  private fun publishSnapshot() {
    val groups = player.currentTracks.groups
    val trackChapters = groups.flatMap { group ->
      (0 until group.length).flatMap { index ->
        group.getTrackFormat(index).metadata?.let(::metadataEntriesToChapters).orEmpty()
      }
    }
    val chapters = (metadataChapters + trackChapters)
      .distinctBy { it.startSeconds to it.title }
      .sortedBy { it.startSeconds }
    fun tracksOfType(type: Int, fallback: String): List<NativeTrack> =
      groups.mapIndexedNotNull { groupIndex, group ->
        if (group.type != type) return@mapIndexedNotNull null
        (0 until group.length).mapNotNull { trackIndex ->
          val format = group.getTrackFormat(trackIndex)
          val groupId = group.mediaTrackGroup.id
          val formatId = format.id
          val formatLabel = format.label
          val externalUri = when {
            groupId.startsWith("external:") -> groupId.removePrefix("external:")
            formatId?.startsWith("external:") == true -> formatId.removePrefix("external:")
            formatLabel?.startsWith("external:") == true -> formatLabel.removePrefix("external:")
            activeSubtitleUris.containsKey(groupId) -> activeSubtitleUris[groupId]
            formatId != null && activeSubtitleUris.containsKey(formatId) -> activeSubtitleUris[formatId]
            formatLabel != null && activeSubtitleLabels.containsKey(formatLabel) -> activeSubtitleLabels[formatLabel]
            else -> null
          }
          val isExternal = externalUri != null
          NativeTrack(
            groupIndex = groupIndex,
            trackIndex = trackIndex,
            type = group.type,
            label = format.label?.takeIf { it.isNotBlank() && !it.startsWith("external:") }
              ?: externalUri?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
              ?: format.language
              ?: "$fallback ${trackIndex + 1}",
            language = format.language,
            formatId = externalUri?.let { "external:$it" } ?: format.id,
            external = isExternal,
            selected = if (type == C.TRACK_TYPE_TEXT) {
              if (selectedNativeSubtitleKey != null) {
                selectedNativeSubtitleKey == (groupIndex to trackIndex)
              } else {
                group.isTrackSelected(trackIndex)
              }
            } else group.isTrackSelected(trackIndex),
          )
        }
      }.flatten()
    val subtitles = tracksOfType(C.TRACK_TYPE_TEXT, "Subtitle")
    val audioTracks = tracksOfType(C.TRACK_TYPE_AUDIO, "Audio")
    val video = groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
      ?.getTrackFormat(0)
    val audio = groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
      ?.getTrackFormat(0)
    val reportedDurationMs = player.duration
      .takeIf { it != C.TIME_UNSET && it > 0L }
      ?.also { lastKnownDurationMs = it }
      ?: lastKnownDurationMs
    val colorInfo = video?.colorInfo
    val dynamicRange = video?.let {
      val mime = it.sampleMimeType.orEmpty().lowercase()
      val codecs = it.codecs.orEmpty().lowercase()
      when {
        mime.contains("dolby-vision") || codecs.startsWith("dvhe") || codecs.startsWith("dvh1") -> "Dolby Vision"
        colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
        colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
        else -> "SDR"
      }
    }
    val colorSpace =
      when (colorInfo?.colorSpace) {
        C.COLOR_SPACE_BT2020 -> "BT.2020"
        C.COLOR_SPACE_BT709 -> "BT.709"
        else -> null
      }
    val declaredVideoBitrate = video?.bitrate?.takeIf { it > 0 } ?: 0
    val estimatedVideoBitrate =
      if (declaredVideoBitrate == 0 && sourceSizeBytes > 0L && reportedDurationMs > 0L) {
        ((sourceSizeBytes * 8_000L) / reportedDurationMs)
          .coerceIn(1L, Int.MAX_VALUE.toLong())
          .toInt()
      } else {
        0
      }
    val currentPos = (pendingSeekDisplayPositionMs ?: player.currentPosition).coerceAtLeast(0L)
    if (currentPos > 0L) lastKnownPositionMs = currentPos
    _positionMs.value = currentPos
    val resolvedVideoBitrate = declaredVideoBitrate.takeIf { it > 0 } ?: estimatedVideoBitrate
    val resolvedAudioBitrate = audio?.bitrate?.takeIf { it > 0 } ?: 0
    val streamAheadBytes = offHeapSessionManager.totalBufferedAheadBytes()
    val combinedBufferedMs = computeCombinedBufferedDurationMs(
      exoplayerBufferedMs = player.totalBufferedDuration.coerceAtLeast(0L),
      streamAheadBytes = streamAheadBytes,
      bitrateBps = resolvedVideoBitrate + resolvedAudioBitrate,
      positionMs = currentPos,
      durationMs = reportedDurationMs,
    )
    _snapshot.value = NativePlaybackSnapshot(
      isPlaying = player.isPlaying,
      isReady = player.playbackState == Player.STATE_READY,
      isBuffering = player.playbackState == Player.STATE_BUFFERING,
      isLoading = player.isLoading || offHeapSessionManager.isActivelyDownloading(),
      isEnded = player.playbackState == Player.STATE_ENDED,
      positionMs = currentPos,
      durationMs = reportedDurationMs,
      totalBufferedDurationMs = combinedBufferedMs,
      videoWidth = video?.width ?: 0,
      videoHeight = video?.height ?: 0,
      videoMimeType = video?.sampleMimeType,
      videoCodec = video?.codecs,
      videoDecoder = videoDecoderName,
      audioDecoder = audioDecoderName,
      videoDynamicRange = dynamicRange,
      videoColorSpace = colorSpace,
      videoBitrate = resolvedVideoBitrate,
      audioCodec = audio?.codecs ?: audio?.sampleMimeType,
      audioBitrate = resolvedAudioBitrate,
      audioChannels = audio?.channelCount ?: 0,
      audioSampleRate = audio?.sampleRate ?: 0,
      speed = player.playbackParameters.speed,
      streamBufferedBytes = streamAheadBytes,
      streamBufferCapacityBytes = offHeapSessionManager.capacityBytes,
      subtitleTracks = subtitles,
      audioTracks = audioTracks,
      chapters = chapters,
    )
  }

  /** Publishes only rapidly changing playback values; track/metadata enumeration is expensive. */
  private fun publishPlaybackSnapshot() {
    val previous = _snapshot.value
    val reportedDurationMs = player.duration
      .takeIf { it != C.TIME_UNSET && it > 0L }
      ?.also { lastKnownDurationMs = it }
      ?: lastKnownDurationMs
    val currentPos = (pendingSeekDisplayPositionMs ?: player.currentPosition).coerceAtLeast(0L)
    if (currentPos > 0L) lastKnownPositionMs = currentPos
    _positionMs.value = currentPos
    val isPlaying = player.isPlaying
    val isReady = player.playbackState == Player.STATE_READY
    val isBuffering = player.playbackState == Player.STATE_BUFFERING
    val isLoading = player.isLoading || offHeapSessionManager.isActivelyDownloading()
    val isEnded = player.playbackState == Player.STATE_ENDED
    val streamAheadBytes = offHeapSessionManager.totalBufferedAheadBytes()
    val buffered = computeCombinedBufferedDurationMs(
      exoplayerBufferedMs = player.totalBufferedDuration.coerceAtLeast(0L),
      streamAheadBytes = streamAheadBytes,
      bitrateBps = previous.videoBitrate + previous.audioBitrate,
      positionMs = currentPos,
      durationMs = reportedDurationMs,
    )
    val speed = player.playbackParameters.speed

    val prevChapterIdx = previous.chapters.indexOfLast { it.startSeconds <= previous.positionMs / 1000f }
    val newChapterIdx = previous.chapters.indexOfLast { it.startSeconds <= currentPos / 1000f }
    val chapterChanged = prevChapterIdx != newChapterIdx

    if (previous.isPlaying == isPlaying &&
      previous.isReady == isReady &&
      previous.isBuffering == isBuffering &&
      previous.isLoading == isLoading &&
      previous.isEnded == isEnded &&
      previous.speed == speed &&
      previous.durationMs == reportedDurationMs &&
      kotlin.math.abs(previous.totalBufferedDurationMs - buffered) < 500L &&
      kotlin.math.abs(previous.streamBufferedBytes - streamAheadBytes) < 1_048_576L &&
      !chapterChanged
    ) {
      return
    }

    _snapshot.value = previous.copy(
      isPlaying = isPlaying,
      isReady = isReady,
      isBuffering = isBuffering,
      isLoading = isLoading,
      isEnded = isEnded,
      positionMs = currentPos,
      durationMs = reportedDurationMs,
      totalBufferedDurationMs = buffered,
      speed = speed,
      streamBufferedBytes = streamAheadBytes,
      streamBufferCapacityBytes = offHeapSessionManager.capacityBytes,
    )
  }

  private fun computeCombinedBufferedDurationMs(
    exoplayerBufferedMs: Long,
    streamAheadBytes: Long,
    bitrateBps: Int,
    positionMs: Long,
    durationMs: Long,
  ): Long {
    val streamAheadMs = if (streamAheadBytes > 0L && bitrateBps > 0) {
      ((streamAheadBytes * 8_000L) / bitrateBps).coerceIn(0L, 600_000L)
    } else {
      0L
    }
    val combined = exoplayerBufferedMs + streamAheadMs
    return if (durationMs > 0L) {
      combined.coerceAtMost((durationMs - positionMs).coerceAtLeast(0L))
    } else {
      combined
    }
  }

  private fun metadataEntriesToChapters(metadata: Metadata): List<NativeChapter> =
    (0 until metadata.length()).mapNotNull { index ->
      val entry = metadata.get(index)
      if (entry is Chapter) {
        val startTimeMs = entry.getStartTimeMs()
        if (startTimeMs == C.TIME_UNSET || startTimeMs < 0L) return@mapNotNull null
        val title = entry.getTitle()?.value?.trim().orEmpty()
        return@mapNotNull NativeChapter(
          title.ifBlank { "Chapter ${index + 1}" },
          startTimeMs / 1000f,
        )
      }
      if (!entry.javaClass.simpleName.contains("chapter", ignoreCase = true)) return@mapNotNull null
      val startTimeMs = runCatching {
        entry.javaClass.methods.firstOrNull { it.name == "getStartTimeMs" }?.invoke(entry) as? Number
      }.getOrNull()
      val startUs = startTimeMs?.toLong()?.times(1000L) ?: sequenceOf("getStartTimeUs", "getChapterTimeStart")
        .mapNotNull { method ->
          runCatching {
            entry.javaClass.methods.firstOrNull { it.name == method }?.invoke(entry) as? Number
          }.getOrNull()
        }.firstOrNull()
        ?: sequenceOf("startTimeUs", "chapterTimeStart")
          .mapNotNull { field ->
            runCatching {
              entry.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(entry) as Number
            }.getOrNull()
          }.firstOrNull()
        ?: return@mapNotNull null
      val title = sequenceOf("getTitle", "getChapterString")
        .mapNotNull { method ->
          runCatching {
            val value = entry.javaClass.methods.firstOrNull { it.name == method }?.invoke(entry)
            when (value) {
              is String -> value
              null -> null
              else -> value.javaClass.methods.firstOrNull { it.name == "getValue" }?.invoke(value) as? String
            }
          }.getOrNull()
        }.firstOrNull()
        ?: sequenceOf("title", "chapterString")
          .mapNotNull { field ->
            runCatching {
              entry.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(entry) as? String
            }.getOrNull()
          }.firstOrNull()
        ?: "Chapter ${index + 1}"
      NativeChapter(title, (startUs.toLong() / 1_000_000f).coerceAtLeast(0f))
    }

  private fun startTimelineUpdates() {
    loopHandler.removeCallbacks(timelineRunnable)
    if (player.currentMediaItem != null) loopHandler.post(timelineRunnable)
  }
}

/**
 * Subclasses DefaultLoadControl with deterministic hysteresis between [minBufferMs] (3s, scaled
 * by playback speed) and [maxBufferMs] (20s), clamped by Dalvik allocator budget and JVM heap headroom.
 */
internal class DynamicLoadControl(
  targetDalvikMb: Int,
  private val allocator: DefaultAllocator,
  startBufferMs: Int,
) : DefaultLoadControl(
  allocator,
  /* minBufferMs = */ 3_000,
  /* minBufferForLocalPlaybackMs = */ 3_000,
  /* maxBufferMs = */ 20_000,
  /* maxBufferForLocalPlaybackMs = */ 20_000,
  /* bufferForPlaybackMs = */ startBufferMs,
  /* bufferForPlaybackForLocalPlaybackMs = */ startBufferMs,
  /* bufferForPlaybackAfterRebufferMs = */ 2_000,
  /* bufferForPlaybackAfterRebufferForLocalPlaybackMs = */ 2_000,
  /* targetBufferBytes = */ targetDalvikMb * 1024 * 1024,
  /* prioritizeTimeOverSizeThresholds = */ false,
  /* prioritizeTimeOverSizeThresholdsForLocalPlayback = */ false,
  /* backBufferDurationMs = */ if (targetDalvikMb <= 48) 0 else 2_000,
  /* retainBackBufferFromKeyframe = */ false,
) {
  private val bufferTargetBytes = targetDalvikMb.toLong() * 1024L * 1024L
  private val backBufferDurationUsValue = if (targetDalvikMb <= 48) 0L else 2_000_000L
  private var isLoading = false

  init {
    allocator.setTargetBufferSize(bufferTargetBytes.toInt())
  }

  override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
    val runtime = Runtime.getRuntime()
    val usedHeap = runtime.totalMemory() - runtime.freeMemory()
    val freeHeap = (runtime.maxMemory() - usedHeap).coerceAtLeast(0L)
    return evaluateShouldContinueLoading(
      allocatedBytes = allocator.totalBytesAllocated.toLong(),
      bufferedUs = parameters.bufferedDurationUs,
      playbackSpeed = parameters.playbackSpeed,
      freeHeapBytes = freeHeap,
      maxHeapBytes = runtime.maxMemory(),
    )
  }

  internal fun evaluateShouldContinueLoading(
    allocatedBytes: Long,
    bufferedUs: Long,
    playbackSpeed: Float,
    freeHeapBytes: Long,
    maxHeapBytes: Long,
  ): Boolean {
    // 1. Hard Dalvik sample-queue ceiling (32-64MB); heavy bytes sit off-heap in SharedMemory.
    if (allocatedBytes >= bufferTargetBytes) {
      isLoading = false
      return false
    }

    // 2. Minimum starvation guard checked BEFORE soft heap headroom so decoded sample queue
    // never drops to 0 and triggers StuckPlayerException / unintended MPV fallback.
    val speed = playbackSpeed.coerceAtLeast(1f)
    val minBufferUs = (3_000_000.0 * speed).toLong().coerceAtMost(12_000_000L)
    if (bufferedUs < minBufferUs) {
      isLoading = true
      return true
    }

    // 3. Soft Dalvik heap headroom guardian (>= min(96MB, maxHeap/4) reserved for UI/bitmaps/codecs).
    val minHeadroomBytes = minOf(96L * 1024L * 1024L, maxHeapBytes / 4L)
    if (freeHeapBytes < minHeadroomBytes) {
      isLoading = false
      return false
    }

    // 4. Time ceiling guard (max 20s sample queue in Dalvik; off-heap ring buffers ahead up to stream budget).
    if (bufferedUs >= 20_000_000L) {
      isLoading = false
      return false
    }

    return isLoading
  }

  override fun getBackBufferDurationUs(playerId: PlayerId): Long {
    return backBufferDurationUsValue
  }
}
