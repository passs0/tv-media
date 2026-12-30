package com.tvmedia.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadata as SysMediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView

class PlayerActivity : Activity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var repo: WebDavRepository
    private lateinit var trakt: TraktClient

    private var mediaId: String = ""
    private var mediaUrl: String = ""
    private var mediaTitle: String = ""
    private var mediaArtUrl: String = ""
    private var mediaIsSeries: Boolean = false
    private var playbackEnded: Boolean = false
    private var mediaSession: MediaSession? = null
    private var currentSubFile: java.io.File? = null
    private var currentSubLang: String = "eng"
    private var subtitleOffsetMs: Long = 0L
    private var externalSubCues: List<OpenSubtitlesClient.SubtitleCue> = emptyList()
    private var lastRenderedCueKey: String = ""
    private var autoSubAttemptedForUrl: String = ""

    private lateinit var hudOverlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var topActionsRow: LinearLayout
    private lateinit var tvHudTitle: TextView
    private lateinit var tvStatusPill: TextView
    private lateinit var btnNextEp: TextView
    private lateinit var btnFloatingNextEp: TextView
    private lateinit var btnFloatingSkipIntro: TextView
    private lateinit var btnScreenshot: TextView
    private lateinit var tvAudioHint: TextView
    private lateinit var tvSubHint: TextView
    private lateinit var tvControlsHint: TextView
    private lateinit var tvElapsed: TextView
    private lateinit var tvRemaining: TextView
    private lateinit var seekProgress: ProgressBar
    private lateinit var seekThumb: View

    private lateinit var scrubPreviewCard: LinearLayout
    private lateinit var ivScrubThumb: ImageView
    private lateinit var tvScrubTime: TextView
    private lateinit var qrOverlay: FrameLayout
    private lateinit var ivQrCode: ImageView
    private lateinit var ivQrThumb: ImageView
    private lateinit var tvQrUrl: TextView

    private lateinit var scrubPreviewManager: ScrubPreviewManager
    private lateinit var screenshotServer: ScreenshotShareServer
    private lateinit var loadingSpinner: ProgressBar

    private var isScrubbing = false
    private var actionsVisible = false
    private var preloadedUrl = ""
    private var scrubStartMs = 0L
    private var scrubTargetMs = 0L
    private var nextPromptDismissed = false
    private var autoNextCountdown = 0
    private var introWindow: IntroWindow? = null
    private var introPromptDismissed = false
    private var introResolveGen = 0
    private var errorRetryCount = 0
    private var lastKnownPosMs = 0L

    private val commitScrubRunnable = Runnable { commitScrub() }
    private val screenshotPurgeTick = object : Runnable {
        override fun run() {
            screenshotServer.purgeExpired()
            uiHandler.postDelayed(this, 60_000L)
        }
    }
    private val autoNextTick = object : Runnable {
        override fun run() {
            if (autoNextCountdown <= 0) {
                playNextEpisode()
            } else {
                val next = nextEpisode()
                val label = next?.let { EpisodeNameFormatter.shortPromptLabel(it.title) }.orEmpty()
                tvStatusPill.text = if (label.isNotEmpty()) "Up Next in ${autoNextCountdown}s · $label" else "Up Next in ${autoNextCountdown}s"
                autoNextCountdown--
                uiHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable {
        if (player?.playWhenReady == true) {
            actionsVisible = false
            topActionsRow.visibility = View.GONE
            hudOverlay.animate().alpha(0f).setDuration(220).withEndAction {
                hudOverlay.visibility = View.GONE
            }.start()
        }
    }
    private val tickRunnable = object : Runnable {
        override fun run() {
            updateHudProgress()
            updateExternalSubtitles()
            val delay = if (externalSubCues.isNotEmpty()) 100L else 500L
            uiHandler.postDelayed(this, delay)
        }
    }
    private val progressSaveTick = object : Runnable {
        override fun run() {
            persistProgress()
            uiHandler.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        repo = WebDavRepository(this)
        trakt = TraktClient(this)
        scrubPreviewManager = ScrubPreviewManager()
        screenshotServer = ScreenshotShareServer(this)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        val title = intent.getStringExtra("title") ?: ""
        mediaId = intent.getStringExtra("id") ?: ""
        mediaUrl = url
        mediaTitle = title
        mediaArtUrl = intent.getStringExtra("art") ?: ""
        mediaIsSeries = intent.getBooleanExtra("isSeries", false)
        val resumeMs = intent.getLongExtra("pos", 0L)
        initMediaSession()

        val typography = Typography(this)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            keepScreenOn = true
            isFocusable = true
            isFocusableInTouchMode = true
            subtitleView?.apply {
                setStyle(
                    CaptionStyleCompat(
                        Color.WHITE,
                        Color.TRANSPARENT,
                        Color.TRANSPARENT,
                        CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                        Color.argb(230, 0, 0, 0),
                        typography.semibold
                    )
                )
                setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, repo.subtitleTextSizeSp)
                setBottomPaddingFraction(0.08f)
                setApplyEmbeddedStyles(true)
                setApplyEmbeddedFontSizes(false)
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            visibility = View.VISIBLE
        }
        root.addView(loadingSpinner, FrameLayout.LayoutParams(
            dp(44), dp(44), Gravity.CENTER
        ))

        hudOverlay = buildAppleTvHud(typography, title)
        root.addView(hudOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        btnFloatingNextEp = buildFloatingPillButton(typography, "Next Episode ⏭")
        root.addView(btnFloatingNextEp, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply {
            bottomMargin = dp(52)
            rightMargin = dp(24)
        })

        btnFloatingSkipIntro = buildFloatingPillButton(typography, "Skip Intro ⏭").apply {
            setOnClickListener { skipIntro() }
        }
        root.addView(btnFloatingSkipIntro, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply {
            bottomMargin = dp(52)
            rightMargin = dp(24)
        })

        qrOverlay = buildQrOverlay(typography)
        root.addView(qrOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        setContentView(root)
        scrubPreviewManager.setSource(url, repo.authHeader())

        val httpFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(mapOf("Authorization" to repo.authHeader()))
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .experimentalSetTextTrackTranscodingEnabled(false)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .experimentalParseSubtitlesDuringExtraction(false)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(5))

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildTextRenderers(
                context: android.content.Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>
            ) {
                val textRenderer = TextRenderer(output, outputLooper)
                textRenderer.experimentalSetLegacyDecodingEnabled(true)
                out.add(textRenderer)
            }
        }
            .setEnableDecoderFallback(true)
            .apply {
                if (repo.preferSoftwareDecoder) {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                }
            }
        trackSelector = DefaultTrackSelector(this).apply {
            val prefLang = repo.defaultSubtitleLang
            val builder = buildUponParameters()
            if (prefLang == "off") {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else if (prefLang.isNotEmpty()) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(prefLang)
            }
            setParameters(builder)
        }

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
        player = exo
        playerView.player = exo

        val exoItem = ExoMediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()
        exo.setMediaItem(exoItem)
        if (resumeMs > 5000L) exo.seekTo(resumeMs)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                loadingSpinner.visibility = if (playbackState == Player.STATE_BUFFERING && !isScrubbing) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_READY) {
                    errorRetryCount = 0
                    updatePlayPauseLabel()
                    if (mediaId.isNotEmpty()) {
                        val pos = exo.currentPosition.coerceAtLeast(1500L)
                        lastKnownPosMs = pos
                        val dur = exo.duration.coerceAtLeast(0L)
                        if (dur > 0L && mediaUrl != preloadedUrl) {
                            preloadedUrl = mediaUrl
                            scrubPreviewManager.preload(dur, pos)
                        }
                        repo.saveProgress(mediaId, pos, dur, mediaUrl, mediaTitle)
                        if (trakt.isSignedIn) {
                            val pct = if (dur > 0L) (pos * 100.0) / dur else 1.0
                            Thread { trakt.scrobble("start", mediaTitle, mediaIsSeries, pct) }.start()
                        }
                        updateHudProgress()
                    }
                } else if (playbackState == Player.STATE_ENDED && mediaId.isNotEmpty()) {
                    playbackEnded = true
                    if (mediaIsSeries) repo.setEpisodeWatched(mediaUrl, true)
                    if (trakt.isSignedIn) {
                        Thread { trakt.scrobble("stop", mediaTitle, mediaIsSeries, 100.0) }.start()
                    }
                    if (hasNextEpisode()) {
                        btnNextEp.visibility = View.VISIBLE
                        showHud(autoHide = false)
                        if (repo.autoPlayNextEpisode) {
                            autoNextCountdown = 5
                            uiHandler.removeCallbacks(autoNextTick)
                            uiHandler.post(autoNextTick)
                        }
                    } else {
                        repo.setWatched(mediaId, true)
                        showHud(autoHide = false)
                    }
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (tracks.groups.isNotEmpty() &&
                    autoSubAttemptedForUrl != mediaUrl &&
                    currentSubFile == null &&
                    externalSubCues.isEmpty() &&
                    repo.defaultSubtitleLang != "off"
                ) {
                    val hasEmbeddedSubs = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
                    if (!hasEmbeddedSubs) {
                        autoSubAttemptedForUrl = mediaUrl
                        autoDownloadSubtitles(mediaUrl, mediaTitle, mediaIsSeries)
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    playerView.subtitleView?.setCues(emptyList())
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.e("PlayerActivity", "Playback error (${error.errorCodeName}): ${error.message}", error)
                val resumePos = exo.currentPosition.coerceAtLeast(lastKnownPosMs)
                if (errorRetryCount < 3 && !isFinishing && !isDestroyed) {
                    errorRetryCount++
                    loadingSpinner.visibility = View.VISIBLE
                    tvStatusPill.text = "Reconnecting ($errorRetryCount/3)…"
                    showHud(autoHide = false)
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed && player === exo) {
                            exo.seekTo(resumePos)
                            exo.prepare()
                            exo.playWhenReady = true
                        }
                    }, 1200L * errorRetryCount)
                } else if (!isFinishing && !isDestroyed) {
                    loadingSpinner.visibility = View.GONE
                    val msg = error.cause?.localizedMessage ?: error.localizedMessage ?: error.errorCodeName
                    TvMenuDialog.showOptions(
                        this@PlayerActivity,
                        "Playback Interrupted",
                        listOf("Retry Playback", "Close Player")
                    ) { which ->
                        if (which == 0) {
                            errorRetryCount = 0
                            loadingSpinner.visibility = View.VISIBLE
                            exo.seekTo(resumePos)
                            exo.prepare()
                            exo.playWhenReady = true
                        } else {
                            finish()
                        }
                    }
                    Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_LONG).show()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playerView.keepScreenOn = true
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                updatePlayPauseLabel()
                updateMediaSessionState()
                if (!playWhenReady) showHud(autoHide = false) else showHud(autoHide = true)
            }
        })
        exo.prepare()
        exo.playWhenReady = true
        updateMediaSessionMeta()
        updateMediaSessionState()
        showHud(autoHide = true)
        uiHandler.post(tickRunnable)
        uiHandler.postDelayed(progressSaveTick, 10_000L)
        uiHandler.postDelayed(screenshotPurgeTick, 60_000L)
        resolveIntroAsync()
        if (mediaIsSeries) enrichQueueEpisodeNamesAsync()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun buildAppleTvHud(typography: Typography, title: String): FrameLayout {
        val overlay = FrameLayout(this)

        // Bottom gradient scrim
        val bottomScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.argb(220, 0, 0, 0))
            )
        }
        overlay.addView(bottomScrim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(170), Gravity.BOTTOM
        ))

        // Top gradient scrim
        val topScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.TRANSPARENT, Color.argb(190, 0, 0, 0))
            )
        }
        overlay.addView(topScrim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(120), Gravity.TOP
        ))

        // Top bar: Title + Status pill on left, action pills on right
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(22), dp(28), 0)
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvHudTitle = TextView(this).apply {
            text = title
            typeface = typography.displayBold
            textSize = 22f
            setTextColor(Color.WHITE)
            maxLines = 1
        }
        tvStatusPill = TextView(this).apply {
            text = "Playing"
            typeface = typography.medium
            textSize = 13f
            setTextColor(Color.argb(200, 235, 235, 245))
        }
        titleCol.addView(tvHudTitle)
        titleCol.addView(tvStatusPill)

        btnNextEp = TextView(this).apply {
            text = "Next Episode ⏭"
            styleTopBarPill(this, typography, rightMarginPx = 0)
            visibility = if (hasNextEpisode()) View.VISIBLE else View.GONE
            setOnClickListener { playNextEpisode() }
        }

        btnScreenshot = TextView(this).apply {
            text = "Screenshot · QR"
            styleTopBarPill(this, typography, rightMarginPx = 6)
            visibility = View.GONE
            setOnClickListener { captureAndShareScreenshot() }
        }

        tvAudioHint = TextView(this).apply {
            text = "Audio"
            styleTopBarPill(this, typography, rightMarginPx = 6)
            setOnClickListener { showAudioTrackMenu() }
        }

        tvSubHint = TextView(this).apply {
            text = "Subtitles"
            styleTopBarPill(this, typography, rightMarginPx = 6)
            setOnClickListener { showSubtitleMenu() }
        }
        topActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.END
                bottomMargin = dp(12)
            }
        }
        topActionsRow.addView(tvSubHint)
        topActionsRow.addView(tvAudioHint)
        topActionsRow.addView(btnScreenshot)
        topActionsRow.addView(btnNextEp)

        topBar.addView(titleCol)
        overlay.addView(topBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        // Scrubbing preview card floating above bottom bar
        scrubPreviewCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.argb(235, 20, 20, 24))
                setStroke(dp(1), Color.argb(90, 255, 255, 255))
            }
            setPadding(dp(6), dp(6), dp(6), dp(8))
        }
        ivScrubThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.argb(255, 32, 32, 38))
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(6).toFloat())
                }
            }
        }
        tvScrubTime = TextView(this).apply {
            text = "0:00"
            typeface = typography.semibold
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        scrubPreviewCard.addView(ivScrubThumb, LinearLayout.LayoutParams(dp(200), dp(112)))
        scrubPreviewCard.addView(tvScrubTime, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        overlay.addView(scrubPreviewCard, FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ).apply {
            bottomMargin = dp(56)
            leftMargin = dp(24)
        })

        // Bottom scrub bar
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(28), dp(12), dp(28), dp(22))
        }
        val seekContainer = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20))
        }
        seekProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            val track = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(Color.argb(76, 255, 255, 255))
            }
            val fill = ClipDrawable(
                GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat()
                    setColor(Color.WHITE)
                },
                Gravity.START,
                ClipDrawable.HORIZONTAL
            )
            progressDrawable = LayerDrawable(arrayOf(track, fill)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(5), Gravity.CENTER_VERTICAL)
        }
        seekThumb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            elevation = 8f
            layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER_VERTICAL or Gravity.START)
        }
        seekContainer.addView(seekProgress)
        seekContainer.addView(seekThumb)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        tvElapsed = TextView(this).apply {
            text = "0:00"
            typeface = typography.medium
            textSize = 13f
            fontFeatureSettings = "tnum"
            setTextColor(Color.argb(235, 255, 255, 255))
        }
        tvControlsHint = TextView(this).apply {
            text = "Play / Pause  ·  ±10s  ·  ▲ Controls  ·  ▼ Hide"
            typeface = typography.regular
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.argb(150, 235, 235, 245))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvRemaining = TextView(this).apply {
            text = "-0:00"
            typeface = typography.medium
            textSize = 13f
            fontFeatureSettings = "tnum"
            setTextColor(Color.argb(235, 255, 255, 255))
        }
        timeRow.addView(tvElapsed)
        timeRow.addView(tvControlsHint)
        timeRow.addView(tvRemaining)

        bottomBar.addView(topActionsRow)
        bottomBar.addView(seekContainer)
        bottomBar.addView(timeRow)
        overlay.addView(bottomBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ))

        return overlay
    }

    private fun styleTopBarPill(view: TextView, typography: Typography, rightMarginPx: Int) {
        view.typeface = typography.semibold
        view.textSize = 13f
        view.setTextColor(Color.WHITE)
        view.isFocusable = true
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 40f
            setColor(Color.argb(175, 28, 28, 34))
            setStroke(dp(1), Color.argb(45, 255, 255, 255))
        }
        view.setPadding(24, 12, 24, 12)
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = rightMarginPx }
        view.setOnFocusChangeListener { v, hasFocus ->
            val s = if (hasFocus) 1.07f else 1.0f
            v.animate().scaleX(s).scaleY(s).setDuration(130)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
            (v.background as? GradientDrawable)?.apply {
                setColor(if (hasFocus) Color.WHITE else Color.argb(175, 28, 28, 34))
                setStroke(dp(1), if (hasFocus) Color.WHITE else Color.argb(45, 255, 255, 255))
            }
            (v as TextView).setTextColor(if (hasFocus) Color.BLACK else Color.WHITE)
        }
    }

    private fun buildFloatingPillButton(typography: Typography, label: String): TextView {
        return TextView(this).apply {
            text = label
            typeface = typography.semibold
            textSize = 14f
            setTextColor(Color.BLACK)
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 48f
                setColor(Color.argb(235, 255, 255, 255))
            }
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
            setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.06f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(110).start()
                (v.background as? GradientDrawable)?.setColor(
                    if (hasFocus) Color.WHITE else Color.argb(200, 235, 235, 245)
                )
            }
            setOnClickListener { playNextEpisode() }
        }
    }

    private fun buildQrOverlay(typography: Typography): FrameLayout {
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(205, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissQrOverlay() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(245, 24, 24, 28))
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
            setPadding(dp(28), dp(24), dp(28), dp(22))
        }

        val title = TextView(this).apply {
            text = "Screenshot Saved"
            typeface = typography.displayBold
            textSize = 20f
            setTextColor(Color.WHITE)
        }
        val subtitle = TextView(this).apply {
            text = "Scan QR code on your phone to download · Expires in 10 min"
            typeface = typography.regular
            textSize = 13f
            setTextColor(Color.argb(190, 235, 235, 245))
            setPadding(0, dp(4), 0, dp(18))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        ivQrThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.BLACK)
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                }
            }
        }

        val qrBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        ivQrCode = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrBox.addView(ivQrCode, FrameLayout.LayoutParams(dp(180), dp(180)))

        row.addView(ivQrThumb, LinearLayout.LayoutParams(dp(260), dp(146)).apply {
            marginEnd = dp(22)
        })
        row.addView(qrBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        tvQrUrl = TextView(this).apply {
            text = ""
            typeface = typography.medium
            textSize = 12f
            setTextColor(Color.argb(170, 235, 235, 245))
            setPadding(0, dp(14), 0, dp(4))
        }
        val dismissHint = TextView(this).apply {
            text = "Press OK or Back to close"
            typeface = typography.semibold
            textSize = 12f
            setTextColor(Color.argb(140, 235, 235, 245))
        }

        card.addView(title)
        card.addView(subtitle)
        card.addView(row)
        card.addView(tvQrUrl)
        card.addView(dismissHint)

        backdrop.addView(card, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        return backdrop
    }

    private fun showHud(autoHide: Boolean) {
        uiHandler.removeCallbacks(hideHudRunnable)
        hudOverlay.animate().cancel()
        hudOverlay.alpha = 1f
        hudOverlay.visibility = View.VISIBLE
        btnNextEp.visibility = if (hasNextEpisode()) View.VISIBLE else View.GONE
        topActionsRow.visibility = if (actionsVisible && !isScrubbing) View.VISIBLE else View.GONE
        updateHudProgress()
        updatePlayPauseLabel()
        if (autoHide && !isScrubbing && !actionsVisible && player?.playWhenReady == true) {
            uiHandler.postDelayed(hideHudRunnable, 3500L)
        }
    }

    private fun updatePlayPauseLabel() {
        val playing = player?.playWhenReady == true
        tvStatusPill.text = if (playing) "Playing" else "Paused"
        btnScreenshot.visibility = if (playing) View.GONE else View.VISIBLE
        tvControlsHint.text = if (playing) {
            "OK: Pause  ·  ◀ ▶: Scrub  ·  ▲: Controls  ·  ▼: Hide"
        } else {
            "OK: Play  ·  ◀ ▶: Scrub  ·  ▲: Controls & Screenshot  ·  ▼: Hide"
        }
        if (playing && isFocusInTopBar()) {
            actionsVisible = false
            topActionsRow.visibility = View.GONE
            playerView.requestFocus()
        }
    }

    private fun isFocusInTopBar(): Boolean {
        val focused = currentFocus ?: return false
        var p: Any? = focused
        while (p is View) {
            if (p === topActionsRow) return true
            p = p.parent
        }
        return false
    }

    private fun updateHudProgress() {
        val exo = player ?: return
        val pos = if (isScrubbing) scrubTargetMs else exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        tvElapsed.text = formatTime(pos)
        if (dur > 0L) {
            tvRemaining.text = "-${formatTime((dur - pos).coerceAtLeast(0L))}"
            seekProgress.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            val fraction = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            val barW = seekProgress.width
            if (barW > 0) {
                val thumbW = seekThumb.width.takeIf { it > 0 } ?: dp(13)
                seekThumb.translationX = (fraction * barW - thumbW / 2f).coerceIn(0f, (barW - thumbW).toFloat())
            }
        } else {
            tvRemaining.text = ""
            seekProgress.progress = 0
            seekThumb.translationX = 0f
        }
        val thumbScale = if (isScrubbing) 1.35f else 1.0f
        seekThumb.scaleX = thumbScale
        seekThumb.scaleY = thumbScale

        val next = nextEpisode()
        val nearEndThreshold = if (dur > 90_000L) 45_000L else dur / 5L
        val showNearEnd = next != null && !playbackEnded && !nextPromptDismissed && !isScrubbing &&
            dur > 0L && (dur - pos) in 1L..nearEndThreshold
        if (showNearEnd && next != null) {
            val epLabel = EpisodeNameFormatter.shortPromptLabel(next.title)
            btnFloatingNextEp.text = if (epLabel.isNotEmpty()) {
                "Next · $epLabel ⏭"
            } else {
                "Next Episode ⏭"
            }
            if (btnFloatingNextEp.visibility != View.VISIBLE) {
                btnFloatingNextEp.visibility = View.VISIBLE
                if (!isFocusInTopBar() && qrOverlay.visibility != View.VISIBLE) {
                    btnFloatingNextEp.requestFocus()
                }
            }
        } else if (autoNextCountdown <= 0) {
            btnFloatingNextEp.visibility = View.GONE
        }

        val intro = introWindow
        val showIntro = intro != null && !introPromptDismissed && !playbackEnded && !isScrubbing &&
            btnFloatingNextEp.visibility != View.VISIBLE &&
            pos in intro.startMs until (intro.endMs - 1_500L)
        if (showIntro) {
            if (btnFloatingSkipIntro.visibility != View.VISIBLE) {
                btnFloatingSkipIntro.visibility = View.VISIBLE
                if (!isFocusInTopBar() && qrOverlay.visibility != View.VISIBLE) {
                    btnFloatingSkipIntro.requestFocus()
                }
            }
        } else {
            btnFloatingSkipIntro.visibility = View.GONE
        }
    }

    private fun resolveIntroAsync() {
        val gen = ++introResolveGen
        val url = mediaUrl
        val title = mediaTitle
        val isSeries = mediaIsSeries
        val auth = repo.authHeader()
        introWindow = null
        introPromptDismissed = false
        btnFloatingSkipIntro.visibility = View.GONE
        Thread {
            val found = SkipIntroResolver.resolve(url, auth, title, isSeries)
            uiHandler.post {
                if (gen == introResolveGen && !isFinishing && !isDestroyed) {
                    introWindow = found
                }
            }
        }.start()
    }

    private fun skipIntro() {
        val w = introWindow ?: return
        val exo = player ?: return
        exo.seekTo(w.endMs)
        introPromptDismissed = true
        btnFloatingSkipIntro.visibility = View.GONE
        playerView.requestFocus()
        updateHudProgress()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun stepScrub(direction: Int, repeatCount: Int) {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        if (!isScrubbing) {
            isScrubbing = true
            scrubStartMs = exo.currentPosition.coerceAtLeast(0L)
            scrubTargetMs = scrubStartMs
        }
        actionsVisible = false
        topActionsRow.visibility = View.GONE
        btnFloatingNextEp.visibility = View.GONE
        btnFloatingSkipIntro.visibility = View.GONE
        if (isFocusInTopBar()) {
            playerView.requestFocus()
        }

        val stepMs = when {
            repeatCount >= 12 -> 30_000L
            repeatCount >= 4 -> 20_000L
            else -> 10_000L
        }
        val rawTarget = scrubTargetMs + direction * stepMs
        scrubTargetMs = if (dur > 0L) rawTarget.coerceIn(0L, dur) else rawTarget.coerceAtLeast(0L)

        showHud(autoHide = false)
        scrubPreviewCard.visibility = View.VISIBLE
        val deltaSec = (scrubTargetMs - scrubStartMs) / 1000L
        val deltaText = when {
            deltaSec > 0 -> " (+${formatTime(deltaSec * 1000L)})"
            deltaSec < 0 -> " (-${formatTime(-deltaSec * 1000L)})"
            else -> ""
        }
        tvScrubTime.text = "${formatTime(scrubTargetMs)}$deltaText"

        // Position preview card horizontally along the seek bar
        val barWidth = seekProgress.width.takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - dp(48))
        val cardWidth = scrubPreviewCard.width.takeIf { it > 0 } ?: dp(212)
        val fraction = if (dur > 0L) (scrubTargetMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
        val barLeft = dp(24)
        val desiredLeft = (barLeft + barWidth * fraction - cardWidth / 2f).toInt()
        val maxLeft = (resources.displayMetrics.widthPixels - cardWidth - dp(24)).coerceAtLeast(barLeft)
        (scrubPreviewCard.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.leftMargin = desiredLeft.coerceIn(barLeft, maxLeft)
            scrubPreviewCard.layoutParams = lp
        }

        val requestedTarget = scrubTargetMs
        scrubPreviewManager.requestFrame(requestedTarget) { bmp ->
            if (isScrubbing && scrubTargetMs == requestedTarget && bmp != null) {
                ivScrubThumb.setImageBitmap(bmp)
            }
        }

        uiHandler.removeCallbacks(commitScrubRunnable)
        uiHandler.postDelayed(commitScrubRunnable, 450L)
    }

    private fun commitScrub() {
        if (!isScrubbing) return
        uiHandler.removeCallbacks(commitScrubRunnable)
        val exo = player
        val target = scrubTargetMs
        isScrubbing = false
        scrubPreviewCard.visibility = View.GONE
        ivScrubThumb.setImageDrawable(null)
        playerView.subtitleView?.setCues(emptyList())
        lastKnownPosMs = target
        exo?.seekTo(target)
        showHud(autoHide = true)
    }

    private fun captureAndShareScreenshot() {
        val surfaceView = playerView.videoSurfaceView as? SurfaceView
        if (surfaceView == null || surfaceView.width <= 0 || surfaceView.height <= 0) {
            Toast.makeText(this, "Video surface not ready", Toast.LENGTH_SHORT).show()
            return
        }
        val bitmap = Bitmap.createBitmap(surfaceView.width, surfaceView.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(surfaceView, bitmap, { copyResult ->
            if (copyResult != PixelCopy.SUCCESS) {
                bitmap.recycle()
                Toast.makeText(this, "Failed to capture frame", Toast.LENGTH_SHORT).show()
                return@request
            }
            // Composite rendered subtitles onto the video frame if visible
            playerView.subtitleView?.let { subView ->
                if (subView.visibility == View.VISIBLE && subView.width > 0 && subView.height > 0) {
                    val canvas = Canvas(bitmap)
                    canvas.save()
                    canvas.scale(
                        bitmap.width.toFloat() / subView.width.toFloat(),
                        bitmap.height.toFloat() / subView.height.toFloat()
                    )
                    subView.draw(canvas)
                    canvas.restore()
                }
            }
            Thread {
                val shared = screenshotServer.saveAndShare(bitmap, mediaTitle)
                val qrBmp = shared?.let { screenshotServer.generateQrBitmap(it.shareUrl) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        bitmap.recycle()
                        qrBmp?.recycle()
                        return@runOnUiThread
                    }
                    if (shared == null || qrBmp == null) {
                        bitmap.recycle()
                        Toast.makeText(this, "Could not start local QR share server", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    ivQrThumb.setImageBitmap(bitmap)
                    ivQrCode.setImageBitmap(qrBmp)
                    tvQrUrl.text = shared.shareUrl
                    qrOverlay.visibility = View.VISIBLE
                    qrOverlay.requestFocus()
                }
            }.start()
        }, uiHandler)
    }

    private fun dismissQrOverlay() {
        qrOverlay.visibility = View.GONE
        ivQrThumb.setImageDrawable(null)
        ivQrCode.setImageDrawable(null)
        showHud(autoHide = false)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val exo = player
        if (exo != null && event.action == KeyEvent.ACTION_DOWN) {
            if (qrOverlay.visibility == View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        dismissQrOverlay()
                        return true
                    }
                }
                return true
            }

            val inTopBar = isFocusInTopBar()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_SPACE -> {
                    if (isScrubbing) {
                        commitScrub()
                        return true
                    }
                    if (autoNextCountdown > 0) {
                        uiHandler.removeCallbacks(autoNextTick)
                        autoNextCountdown = 0
                        playNextEpisode()
                        return true
                    }
                    if (event.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        if (btnFloatingSkipIntro.hasFocus()) {
                            skipIntro()
                            return true
                        }
                        if (btnNextEp.hasFocus() || btnFloatingNextEp.hasFocus()) {
                            playNextEpisode()
                            return true
                        }
                        if (btnScreenshot.hasFocus()) {
                            captureAndShareScreenshot()
                            return true
                        }
                        if (tvAudioHint.hasFocus()) {
                            showAudioTrackMenu()
                            return true
                        }
                        if (tvSubHint.hasFocus()) {
                            showSubtitleMenu()
                            return true
                        }
                    }
                    exo.playWhenReady = !exo.playWhenReady
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (hasNextEpisode()) playNextEpisode()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (isScrubbing) {
                        uiHandler.removeCallbacks(commitScrubRunnable)
                        isScrubbing = false
                        scrubPreviewCard.visibility = View.GONE
                        updateHudProgress()
                        return true
                    }
                    if (actionsVisible || inTopBar) {
                        actionsVisible = false
                        topActionsRow.visibility = View.GONE
                        playerView.requestFocus()
                        showHud(autoHide = true)
                        return true
                    }
                    if (btnFloatingSkipIntro.visibility == View.VISIBLE) {
                        introPromptDismissed = true
                        btnFloatingSkipIntro.visibility = View.GONE
                        playerView.requestFocus()
                        return true
                    }
                    if (btnFloatingNextEp.visibility == View.VISIBLE && autoNextCountdown == 0) {
                        nextPromptDismissed = true
                        btnFloatingNextEp.visibility = View.GONE
                        return true
                    }
                    if (autoNextCountdown > 0) {
                        uiHandler.removeCallbacks(autoNextTick)
                        autoNextCountdown = 0
                        updatePlayPauseLabel()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    exo.playWhenReady = false
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    exo.playWhenReady = true
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (inTopBar && event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        return super.dispatchKeyEvent(event)
                    }
                    stepScrub(+1, event.repeatCount)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (inTopBar && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        return super.dispatchKeyEvent(event)
                    }
                    stepScrub(-1, event.repeatCount)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (hudOverlay.visibility != View.VISIBLE || !actionsVisible || topActionsRow.visibility != View.VISIBLE) {
                        actionsVisible = true
                        showHud(autoHide = false)
                        playerView.requestFocus()
                        return true
                    }
                    if (!inTopBar) {
                        val targetBtn = if (!exo.playWhenReady) btnScreenshot else tvSubHint
                        targetBtn.post { targetBtn.requestFocus() }
                    }
                    return true
                }
                KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_MENU -> {
                    showSubtitleMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (inTopBar) {
                        playerView.requestFocus()
                        return true
                    }
                    uiHandler.removeCallbacks(hideHudRunnable)
                    actionsVisible = false
                    topActionsRow.visibility = View.GONE
                    hudOverlay.animate().cancel()
                    hudOverlay.visibility = View.GONE
                    playerView.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> {
                    showAudioTrackMenu()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showAudioTrackMenu() {
        val exo = player ?: return
        actionsVisible = false
        topActionsRow.visibility = View.GONE
        playerView.requestFocus()
        data class AudioOption(val label: String, val group: TrackGroup, val trackIndex: Int)
        val options = mutableListOf<AudioOption>()
        for (group in exo.currentTracks.groups) {
            if (group.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val langCode = fmt.language?.takeIf { it.isNotEmpty() && it != "und" } ?: ""
                    val langName = if (langCode.isNotEmpty()) {
                        java.util.Locale(langCode).displayLanguage.replaceFirstChar { it.uppercase() }
                    } else {
                        "Track ${options.size + 1}"
                    }
                    val ch = when (fmt.channelCount) {
                        8 -> "7.1"
                        6 -> "5.1"
                        2 -> "Stereo"
                        1 -> "Mono"
                        else -> if (fmt.channelCount > 0) "${fmt.channelCount}ch" else ""
                    }
                    val base = listOfNotNull(
                        fmt.label?.takeIf { it.isNotEmpty() } ?: langName,
                        ch.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ")
                    val mark = if (group.isTrackSelected(i)) "  ✓" else ""
                    options.add(AudioOption("$base$mark", group.mediaTrackGroup, i))
                }
            }
        }
        if (options.isEmpty()) {
            TvMenuDialog.showMessage(this, "Audio Track", "No selectable audio tracks found.", "OK")
            return
        }
        TvMenuDialog.showOptions(this, "Audio Track", options.map { it.label }) { which ->
            val chosen = options[which]
            trackSelector.parameters = trackSelector.parameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setOverrideForType(TrackSelectionOverride(chosen.group, chosen.trackIndex))
                .build()
            showHud(autoHide = true)
        }
    }

    private fun showSubtitleMenu() {
        val exo = player ?: return
        actionsVisible = false
        topActionsRow.visibility = View.GONE
        playerView.requestFocus()
        data class SubOption(val label: String, val group: TrackGroup, val trackIndex: Int)
        val embedded = mutableListOf<SubOption>()
        for (group in exo.currentTracks.groups) {
            if (group.type == C.TRACK_TYPE_TEXT) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val lang = fmt.language?.takeIf { it.isNotEmpty() && it != "und" }?.uppercase()
                    val name = fmt.label?.takeIf { it.isNotEmpty() }
                    val base = listOfNotNull(lang, name).distinct().joinToString(" · ").ifEmpty { "Track ${embedded.size + 1}" }
                    val mark = if (group.isTrackSelected(i)) "  ✓" else ""
                    embedded.add(SubOption("Embedded: $base$mark", group.mediaTrackGroup, i))
                }
            }
        }

        val extraItems = mutableListOf("Download from OpenSubtitles…")
        if (currentSubFile != null) {
            val sec = subtitleOffsetMs / 1000.0
            val sign = if (sec > 0) "+" else ""
            extraItems.add("Sync Subtitle Timing ($sign%.1fs)".format(sec))
        }
        extraItems.add("Turn Off Subtitles")

        val items = embedded.map { it.label } + extraItems

        TvMenuDialog.showOptions(this, "Subtitles", items) { which ->
            val rel = which - embedded.size
            when {
                which < embedded.size -> {
                    externalSubCues = emptyList()
                    currentSubFile = null
                    lastRenderedCueKey = ""
                    playerView.subtitleView?.setCues(emptyList())
                    val chosen = embedded[which]
                    trackSelector.parameters = trackSelector.parameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(chosen.group, chosen.trackIndex))
                        .build()
                }
                rel == 0 -> showOpenSubtitlesPicker()
                currentSubFile != null && rel == 1 -> showSubtitleSyncMenu()
                else -> {
                    externalSubCues = emptyList()
                    currentSubFile = null
                    lastRenderedCueKey = ""
                    playerView.subtitleView?.setCues(emptyList())
                    trackSelector.parameters = trackSelector.parameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                }
            }
        }
    }

    private fun showSubtitleSyncMenu() {
        val deltas = longArrayOf(-5000L, -2000L, -500L, 500L, 2000L, 5000L, 0L)
        val labels = listOf(
            "Earlier  -5.0s",
            "Earlier  -2.0s",
            "Earlier  -0.5s",
            "Later    +0.5s",
            "Later    +2.0s",
            "Later    +5.0s",
            "Reset    (0.0s)"
        )
        val sec = subtitleOffsetMs / 1000.0
        val sign = if (sec > 0) "+" else ""
        TvMenuDialog.showOptions(this, "Subtitle Sync · Current $sign%.1fs".format(sec), labels) { which ->
            val d = deltas[which]
            subtitleOffsetMs = if (d == 0L) 0L else subtitleOffsetMs + d
            updateExternalSubtitles(force = true)
            showHud(autoHide = true)
        }
    }

    private fun attachSubtitleFile(file: java.io.File, lang: String, autoPlay: Boolean = true) {
        val exo = player ?: return
        val parsed = OpenSubtitlesClient.parseSubtitleFile(file)
        if (parsed.isEmpty()) {
            if (autoPlay) {
                Toast.makeText(this, "No readable subtitle cues found", Toast.LENGTH_SHORT).show()
            }
            return
        }
        externalSubCues = parsed
        lastRenderedCueKey = ""
        trackSelector.parameters = trackSelector.parameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        updateExternalSubtitles(force = true)
        if (autoPlay) {
            exo.playWhenReady = true
            showHud(autoHide = true)
        }
    }

    private fun updateExternalSubtitles(force: Boolean = false) {
        val cues = externalSubCues
        if (cues.isEmpty()) return
        val exo = player ?: return
        val pos = if (isScrubbing) scrubTargetMs else exo.currentPosition.coerceAtLeast(0L)
        val targetMs = (pos + subtitleOffsetMs).coerceAtLeast(0L)

        // Binary search for the first cue with startMs > targetMs, then scan backwards for overlaps
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= targetMs) lo = mid + 1 else hi = mid
        }
        val activeCues = ArrayList<OpenSubtitlesClient.SubtitleCue>(2)
        var i = lo - 1
        while (i >= 0 && targetMs - cues[i].startMs <= 30_000L) {
            if (targetMs in cues[i].startMs..cues[i].endMs) {
                activeCues.add(0, cues[i])
            }
            i--
        }
        val deduped = activeCues.distinctBy { "${it.text}|${it.line}|${it.position}|${it.textAlignment}" }
        val key = deduped.joinToString("\u0000") { "${it.text}|${it.line}|${it.position}|${it.textAlignment}" }
        if (!force && key == lastRenderedCueKey) return
        lastRenderedCueKey = key
        val mediaCues = deduped.map { c ->
            androidx.media3.common.text.Cue.Builder()
                .setText(c.text)
                .apply {
                    if (c.line != androidx.media3.common.text.Cue.DIMEN_UNSET) {
                        setLine(c.line, androidx.media3.common.text.Cue.LINE_TYPE_FRACTION)
                        if (c.lineAnchor != androidx.media3.common.text.Cue.TYPE_UNSET) {
                            setLineAnchor(c.lineAnchor)
                        }
                    }
                    if (c.position != androidx.media3.common.text.Cue.DIMEN_UNSET) {
                        setPosition(c.position)
                        if (c.positionAnchor != androidx.media3.common.text.Cue.TYPE_UNSET) {
                            setPositionAnchor(c.positionAnchor)
                        }
                    }
                    if (c.textAlignment != null) {
                        setTextAlignment(c.textAlignment)
                    }
                }
                .build()
        }
        playerView.subtitleView?.setCues(mediaCues)
    }

    private fun pickPreferredSubtitle(
        subs: List<OpenSubtitlesClient.SubtitleOption>,
        prefLang: String
    ): OpenSubtitlesClient.SubtitleOption? {
        if (subs.isEmpty()) return null
        val pref = prefLang.lowercase()
        val exactMatches = when (pref) {
            "eng" -> listOf("eng", "en")
            "zht" -> listOf("zht", "chi", "zho", "zh")
            "chi" -> listOf("chi", "zho", "zh", "zht")
            "jpn" -> listOf("jpn", "ja")
            "kor" -> listOf("kor", "ko")
            else -> listOf(pref)
        }
        for (code in exactMatches) {
            subs.firstOrNull { it.lang.equals(code, ignoreCase = true) }?.let { return it }
        }
        return subs.firstOrNull()
    }

    private fun autoDownloadSubtitles(targetUrl: String, targetTitle: String, isSeries: Boolean) {
        Thread {
            val subs = OpenSubtitlesClient.fetchSubtitles(targetTitle, isSeries)
            val chosen = pickPreferredSubtitle(subs, repo.defaultSubtitleLang) ?: return@Thread
            val file = OpenSubtitlesClient.downloadSubtitle(chosen.url, chosen.id, cacheDir, chosen.lang) ?: return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (mediaUrl != targetUrl || currentSubFile != null || externalSubCues.isNotEmpty()) return@runOnUiThread
                currentSubFile = file
                currentSubLang = chosen.lang
                subtitleOffsetMs = 0L
                attachSubtitleFile(file, chosen.lang, autoPlay = false)
                Toast.makeText(this, "Loaded ${chosen.lang.uppercase()} subtitles", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun showOpenSubtitlesPicker() {
        val loading = TvMenuDialog.showMessage(
            this,
            "OpenSubtitles",
            "Searching OpenSubtitles for \"$mediaTitle\"...",
            "Cancel"
        )

        Thread {
            val subs = OpenSubtitlesClient.fetchSubtitles(mediaTitle, mediaIsSeries)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loading.dismiss()
                if (subs.isEmpty()) {
                    TvMenuDialog.showMessage(
                        this,
                        "OpenSubtitles",
                        "No subtitles found for \"$mediaTitle\".",
                        "OK"
                    )
                    return@runOnUiThread
                }
                TvMenuDialog.showOptions(
                    this,
                    "Choose Subtitle · OpenSubtitles",
                    subs.map { it.label }
                ) { which ->
                    val chosen = subs[which]
                    Thread {
                        val file = OpenSubtitlesClient.downloadSubtitle(chosen.url, chosen.id, cacheDir, chosen.lang)
                        runOnUiThread {
                            if (file == null) return@runOnUiThread
                            currentSubFile = file
                            currentSubLang = chosen.lang
                            subtitleOffsetMs = 0L
                            attachSubtitleFile(file, chosen.lang)
                        }
                    }.start()
                }
            }
        }.start()
    }

    private fun nextEpisode(): EpisodeItem? {
        val nextIdx = PlaybackQueue.index + 1
        return PlaybackQueue.episodes.getOrNull(nextIdx)
    }

    private fun hasNextEpisode(): Boolean = nextEpisode() != null

    private fun playNextEpisode() {
        uiHandler.removeCallbacks(autoNextTick)
        autoNextCountdown = 0
        val nextIdx = PlaybackQueue.index + 1
        val next = PlaybackQueue.episodes.getOrNull(nextIdx) ?: return
        val exo = player ?: return

        PlaybackQueue.index = nextIdx
        playbackEnded = false
        nextPromptDismissed = false
        isScrubbing = false
        actionsVisible = false
        preloadedUrl = ""
        topActionsRow.visibility = View.GONE
        uiHandler.removeCallbacks(commitScrubRunnable)
        scrubPreviewCard.visibility = View.GONE
        mediaUrl = next.url
        mediaTitle = next.title
        currentSubFile = null
        externalSubCues = emptyList()
        lastRenderedCueKey = ""
        subtitleOffsetMs = 0L
        playerView.subtitleView?.setCues(emptyList())
        tvHudTitle.text = mediaTitle
        btnNextEp.visibility = if (hasNextEpisode()) View.VISIBLE else View.GONE
        btnFloatingNextEp.visibility = View.GONE
        btnFloatingSkipIntro.visibility = View.GONE
        scrubPreviewManager.setSource(mediaUrl, repo.authHeader())
        resolveIntroAsync()

        val nextItem = ExoMediaItem.Builder()
            .setUri(mediaUrl)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(mediaTitle).build())
            .build()
        exo.setMediaItem(nextItem, 0L)
        exo.prepare()
        exo.playWhenReady = true
        updateMediaSessionMeta()
        updateMediaSessionState()
        showHud(autoHide = true)
    }

    private fun initMediaSession() {
        val showName = mediaTitle.substringBefore(" · ").trim().ifEmpty { mediaTitle }
        val launchIntent = android.content.Intent.parseUri(
            buildContinueIntentUri(this, mediaId, showName),
            android.content.Intent.URI_INTENT_SCHEME
        )
        val pending = android.app.PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val session = MediaSession(this, "AppleTVMedia").apply {
            setSessionActivity(pending)
            isActive = true
        }
        mediaSession = session
        updateMediaSessionMeta()
    }

    private fun updateMediaSessionMeta() {
        val meta = SysMediaMetadata.Builder()
            .putString(SysMediaMetadata.METADATA_KEY_TITLE, mediaTitle)
            .putString(SysMediaMetadata.METADATA_KEY_ARTIST, "Media")
            .apply {
                if (mediaArtUrl.isNotEmpty()) {
                    putString(SysMediaMetadata.METADATA_KEY_ALBUM_ART_URI, mediaArtUrl)
                }
            }
            .build()
        mediaSession?.setMetadata(meta)
    }

    private fun updateMediaSessionState() {
        val exo = player ?: return
        val state = if (exo.playWhenReady) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(state, exo.currentPosition.coerceAtLeast(0L), 1f)
                .build()
        )
    }

    private fun persistProgress() {
        val exo = player ?: return
        if (mediaId.isNotEmpty() && (exo.currentPosition > 1000L || exo.duration > 0L)) {
            val pos = exo.currentPosition.coerceAtLeast(1500L)
            val dur = exo.duration.coerceAtLeast(0L)
            val nearEnd = dur > 0L && pos >= (dur * 9L) / 10L
            if (playbackEnded || (!mediaIsSeries && nearEnd)) {
                if (mediaIsSeries) repo.setEpisodeWatched(mediaUrl, true)
                if (!mediaIsSeries || !hasNextEpisode()) {
                    repo.setWatched(mediaId, true)
                }
                return
            }
            repo.saveProgress(mediaId, pos, dur, mediaUrl, mediaTitle)
            if (mediaIsSeries && nearEnd) {
                repo.setEpisodeWatched(mediaUrl, true)
            }
            val showName = mediaTitle.substringBefore(" · ").trim().ifEmpty { mediaTitle }
            val epPart = if (mediaIsSeries) {
                val (s, e) = OpenSubtitlesClient.parseSeasonEpisode(mediaTitle)
                if (s > 0 && e > 0) "S$s · E$e"
                else if (mediaTitle.contains(" · ")) mediaTitle.substringAfter(" · ").trim() else ""
            } else ""
            val leftMin = if (dur > pos) ((dur - pos) / 60000L) else 0L
            val sub = listOfNotNull(
                epPart.takeIf { it.isNotEmpty() },
                if (leftMin > 0L) "${leftMin}m left" else null,
                "Media"
            ).joinToString(" · ")
            sendBroadcast(
                android.content.Intent("com.tvhome.app.UPDATE_CONTINUE")
                    .setPackage("com.tvhome.app")
                    .putExtra("packageName", packageName)
                    .putExtra("title", showName)
                    .putExtra("subtitle", sub)
                    .putExtra("artUrl", mediaArtUrl)
                    .putExtra("intentUri", buildContinueIntentUri(this, mediaId, showName))
            )
        }
    }

    private fun enrichQueueEpisodeNamesAsync() {
        val showName = mediaTitle.substringBefore(" · ").trim()
        if (showName.isEmpty() || PlaybackQueue.episodes.isEmpty()) return
        Thread {
            try {
                val q = java.net.URLEncoder.encode(showName, "UTF-8").replace("+", "%20")
                val req = okhttp3.Request.Builder()
                    .url("https://api.tvmaze.com/singlesearch/shows?q=$q&embed=episodes")
                    .build()
                SharedHttp.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val root = org.json.JSONObject(resp.body?.string().orEmpty())
                    val epsArr = root.optJSONObject("_embedded")?.optJSONArray("episodes") ?: return@Thread
                    val map = HashMap<Pair<Int, Int>, String>()
                    for (i in 0 until epsArr.length()) {
                        val o = epsArr.getJSONObject(i)
                        val s = o.optInt("season", 1)
                        val n = o.optInt("number", 0)
                        val name = if (o.isNull("name")) "" else o.optString("name").trim()
                        if (n > 0 && name.isNotEmpty()) map[Pair(s, n)] = name
                    }
                    if (map.isEmpty()) return@Thread
                    val updated = PlaybackQueue.episodes.mapIndexed { idx, ep ->
                        val (s, e) = OpenSubtitlesClient.parseSeasonEpisode(ep.title)
                        val officialName = map[Pair(s, e)]
                        if (!officialName.isNullOrEmpty()) {
                            EpisodeItem("$showName · S$s E$e · $officialName", ep.url)
                        } else {
                            EpisodeItem(EpisodeNameFormatter.formatQueueEpisodeTitle(showName, ep.title, idx + 1), ep.url)
                        }
                    }
                    uiHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            PlaybackQueue.episodes = updated
                            updated.getOrNull(PlaybackQueue.index)?.let { cur ->
                                mediaTitle = cur.title
                                tvHudTitle.text = cur.title
                                updateMediaSessionMeta()
                            }
                            updateHudProgress()
                        }
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    override fun onResume() {
        super.onResume()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playerView.onResume()
    }

    override fun onPause() {
        super.onPause()
        playerView.onPause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        persistProgress()
        val exo = player
        if (exo != null && trakt.isSignedIn && exo.duration > 0L && !playbackEnded) {
            val pct = (exo.currentPosition * 100.0) / exo.duration
            if (pct < 90.0) {
                Thread { trakt.scrobble("pause", mediaTitle, mediaIsSeries, pct) }.start()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        persistProgress()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hideHudRunnable)
        uiHandler.removeCallbacks(tickRunnable)
        uiHandler.removeCallbacks(progressSaveTick)
        uiHandler.removeCallbacks(autoNextTick)
        uiHandler.removeCallbacks(commitScrubRunnable)
        uiHandler.removeCallbacks(screenshotPurgeTick)
        persistProgress()
        scrubPreviewManager.release()
        screenshotServer.stop()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
