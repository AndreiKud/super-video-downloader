package com.myAllVideoBrowser.ui.main.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.setPadding
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.databinding.ViewDataBinding
import androidx.media3.ui.PlayerView.SHOW_BUFFERING_WHEN_PLAYING
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.databinding.FragmentPlayerBinding
import com.myAllVideoBrowser.ui.main.base.BaseFragment
import com.myAllVideoBrowser.databinding.FragmentPlayerButtonsBottomNoShadowBinding
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.get
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import androidx.core.net.toUri


@UnstableApi
class VideoPlayerFragment : BaseFragment() {

    companion object {
        const val VIDEO_URL = "video_url"
        const val VIDEO_HEADERS = "video_headers"
        const val VIDEO_NAME = "video_name"
        const val VIDEO_MIME = "video_mime"
        const val VIDEO_VARIANT = "video_variant"
        const val VIDEO_HEIGHT = "video_height"
        const val VIDEO_FORMAT_ID = "video_format_id"
        private const val MAX_LINEAR_SKIP_BYTES = 16L * 1024 * 1024
        private const val SEEK_INCREMENT_MS = 5_000L
        private const val PREVIOUS_ORIENTATION = "previous_orientation"
    }

    @Inject
    lateinit var viewModelFactory: ViewModelProvider.Factory

    @Inject
    lateinit var appUtil: AppUtil

    @Inject
    lateinit var okHttpClient: OkHttpProxyClient

    @Inject
    lateinit var sharedPrefHelper: SharedPrefHelper

    private var player: ExoPlayer? = null

    private lateinit var videoPlayerViewModel: VideoPlayerViewModel

    private lateinit var dataBinding: PlayerBindingView
    private var rawBinding: ViewDataBinding? = null
    private var previousOrientation: Int? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        videoPlayerViewModel =
            ViewModelProvider(this, viewModelFactory)[VideoPlayerViewModel::class.java]
        // Player UI buttons option: when enabled use the layout variant whose
        // controller has no shadow/dim overlay over the video.
        val binding: ViewDataBinding =
            if (sharedPrefHelper.getIsPlayerButtonsAtBottomNoShadow()) {
                FragmentPlayerButtonsBottomNoShadowBinding.inflate(inflater, container, false)
            } else {
                FragmentPlayerBinding.inflate(inflater, container, false)
            }
        rawBinding = binding
        dataBinding = PlayerBindingView.of(binding)

        arguments?.getString(VIDEO_HEADERS)?.let { rawHeaders ->
            try {
                val headers =
                    Json.parseToJsonElement(rawHeaders).jsonObject.mapValues { (_, value) ->
                        value.jsonPrimitive.content
                    }
                videoPlayerViewModel.setVideoHeaders(headers)
            } catch (_: Throwable) {
                videoPlayerViewModel.setVideoHeaders(emptyMap())
            }
        }
        arguments?.getString(VIDEO_NAME)?.let { videoPlayerViewModel.setVideoName(it) }

        val videoUrlStr = arguments?.getString(VIDEO_URL)
        if (videoUrlStr.isNullOrEmpty()) {
            Toast.makeText(context, "Invalid Video URL", Toast.LENGTH_SHORT).show()
            handleClose()
            return dataBinding.root
        }

        val iUrl = try {
            val parsedUri = videoUrlStr.toUri()
            if (parsedUri.scheme == null) {
                throw Exception("Invalid URI scheme")
            }
            parsedUri
        } catch (_: Throwable) {
            Toast.makeText(context, "Malformed Video URL", Toast.LENGTH_SHORT).show()
            handleClose()
            return dataBinding.root
        }
        videoPlayerViewModel.setVideoUrl(iUrl)

        val url = videoPlayerViewModel.videoUrl.get() ?: Uri.EMPTY
        val headers = videoPlayerViewModel.videoHeaders.get() ?: emptyMap()

        val mediaFactory = createMediaFactory(headers, url)
        val mime = arguments?.getString(VIDEO_MIME)
        val height = arguments?.getInt(VIDEO_HEIGHT) ?: 0
        val formatId = arguments?.getString(VIDEO_FORMAT_ID)
        val variant = arguments?.getString(VIDEO_VARIANT)?.toUri()

        player = ExoPlayer.Builder(requireContext())
            .setRenderersFactory(createRenderFactory())
            .setMediaSourceFactory(mediaFactory)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()

        val currentBinding: PlayerBindingView = dataBinding
        run {
            rawBinding?.let { binding ->
                binding.lifecycleOwner = viewLifecycleOwner
                when (binding) {
                    is FragmentPlayerBinding -> binding.setViewModel(videoPlayerViewModel)
                    is FragmentPlayerButtonsBottomNoShadowBinding -> binding.setViewModel(
                        videoPlayerViewModel
                    )
                }
            }
            currentBinding.toolbar.setNavigationOnClickListener(navigationIconClickListener)
            currentBinding.videoView.player = player
            currentBinding.videoView.setShowBuffering(SHOW_BUFFERING_WHEN_PLAYING)

            player?.addListener(object : Player.Listener {
                private var resumeBeforeSeek: Long? = null

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK && resumeBeforeSeek == null) {
                        resumeBeforeSeek = oldPosition.positionMs.coerceAtLeast(0)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                        resumeBeforeSeek = null
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (mime == null || (height <= 0 && formatId == null && variant == null)) return
                    val current = player ?: return
                    // The master playlist keeps separate audio available even for video-only variants.
                    val hlsId = (current.currentManifest as? HlsManifest)?.multivariantPlaylist
                        ?.variants?.firstOrNull { it.url == variant }?.format?.id
                    val videos = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                        .flatMap { group ->
                            (0 until group.length).filter { group.isTrackSupported(it) }
                                .map { group to it }
                        }
                    // yt-dlp prefixes DASH representation IDs with the extractor's MPD name.
                    val (group, index) = videos.firstOrNull { (group, index) ->
                        val track = group.getTrackFormat(index)
                        val id = track.id
                        if (mime == MimeTypes.APPLICATION_M3U8) {
                            hlsId != null && id == hlsId
                        } else {
                            !id.isNullOrBlank() && (height <= 0 || track.height == height) &&
                                (formatId == id || formatId?.endsWith("-$id") == true)
                        }
                    } ?: videos.firstOrNull { (group, index) ->
                        height > 0 && group.getTrackFormat(index).height == height
                    } ?: return
                    val override = TrackSelectionOverride(group.mediaTrackGroup, index)
                    val params = current.trackSelectionParameters
                    if (params.overrides[group.mediaTrackGroup] != override) {
                        current.trackSelectionParameters = params.buildUpon()
                            .setOverrideForType(override).build()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!isAdded) return
                    val status = generateSequence<Throwable>(error) { it.cause }
                        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                        .firstOrNull()?.responseCode
                    val resume = resumeBeforeSeek
                    val current = player
                    val item = current?.currentMediaItem
                    if (resume != null && item != null &&
                        (status == 416 || error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                    ) {
                        // Recreate the source once so a failed range cannot poison the next read.
                        resumeBeforeSeek = null
                        current.setMediaItem(item, resume)
                        current.prepare()
                        Toast.makeText(context, R.string.seek_unavailable, Toast.LENGTH_SHORT).show()
                        return
                    }
                    val detail = status?.let { "HTTP $it" } ?: error.errorCodeName
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.playback_failed)
                        .setMessage(detail)
                        .setPositiveButton(android.R.string.ok) { _, _ -> handleClose() }
                        .setOnCancelListener { handleClose() }
                        .show()
                }
            })

            if (url != Uri.EMPTY) {
                try {
                    val mediaItem = MediaItem.Builder().setUri(url).setMimeType(mime).build()
                    player?.setMediaItem(mediaItem)
                    player?.prepare()
                    player?.playWhenReady = true
                } catch (e: Throwable) {
                    Toast.makeText(context, "Error loading video: ${e.message}", Toast.LENGTH_LONG)
                        .show()
                    handleClose()
                }
            }
        }

        return dataBinding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyPlayerInsets()
        setupSeekGestures()
        dataBinding.videoView.setFullscreenButtonClickListener(::applyFullscreen)
        if (savedInstanceState?.containsKey(PREVIOUS_ORIENTATION) == true) {
            previousOrientation = savedInstanceState.getInt(PREVIOUS_ORIENTATION)
        }
        if (previousOrientation != null) dataBinding.videoView.setFullscreenButtonState(true)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            if (previousOrientation != null) {
                dataBinding.videoView.setFullscreenButtonState(false)
            } else {
                handleClose()
            }
        }
        handlePlayerEvents()
        videoPlayerViewModel.start()
        getActivity(context)?.let { appUtil.hideSystemUI(it.window, dataBinding.root) }
    }

    private fun setupSeekGestures() {
        val videoView = dataBinding.videoView
        val density = resources.displayMetrics.density
        val standard = rawBinding is FragmentPlayerBinding
        if (standard) {
            videoView.findViewById<View>(androidx.media3.ui.R.id.exo_controls_background)
                ?.setBackgroundColor(0x40000000)
        }
        val size = ((if (standard) 60 else 48) * density).toInt()
        listOf(
            androidx.media3.ui.R.id.exo_rew, androidx.media3.ui.R.id.exo_ffwd,
            androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount
        ).forEach { id ->
            videoView.findViewById<View>(id)?.apply {
                updateLayoutParams<ViewGroup.LayoutParams> {
                    width = size
                    height = size
                }
                if (!standard) setPadding((10 * density).toInt())
            }
        }
        videoView.findViewById<View>(androidx.media3.ui.R.id.exo_progress)
            ?.updateLayoutParams<ViewGroup.LayoutParams> { height = (36 * density).toInt() }

        val gestures = object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (videoView.isAttachedToWindow) videoView.performClick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val current = videoView.player ?: return false
                if (e.x < videoView.width / 2f) {
                    if (current.isCommandAvailable(Player.COMMAND_SEEK_BACK)) current.seekBack()
                } else {
                    if (current.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)) current.seekForward()
                }
                return true
            }
        }
        val detector = GestureDetector(videoView.context, gestures)
        detector.setIsLongpressEnabled(false)
        // Let child buttons and the timeline handle their own touches before the video surface.
        videoView.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun applyPlayerInsets() {
        val controls = dataBinding.videoView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_controller)
        // Media3 lays out the dim layer across the entire controller, including its padding.
        controls?.clipToPadding = false
        ViewCompat.setOnApplyWindowInsetsListener(dataBinding.root) { _, insets ->
            // Transient system bars overlay immersive video without resizing the window.
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            dataBinding.toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                setMargins(safe.left, safe.top, safe.right, 0)
            }
            controls?.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(dataBinding.root)
    }

    private fun getActivity(context: Context?): Activity? {
        if (context == null) {
            return null
        } else if (context is ContextWrapper) {
            return if (context is Activity) {
                context
            } else {
                getActivity(context.baseContext)
            }
        }
        return null
    }

    override fun onDestroyView() {
        getActivity(context)?.let { appUtil.showSystemUI(it.window, dataBinding.root) }
        videoPlayerViewModel.stop()
        dataBinding.videoView.player = null
        player?.release()
        player = null
        rawBinding = null
        super.onDestroyView()
    }

    private val navigationIconClickListener = View.OnClickListener {
        handleClose()
    }

    private fun handlePlayerEvents() {
        videoPlayerViewModel.stopPlayerEvent.observe(viewLifecycleOwner) {
            player?.stop()
        }
    }

    private fun createRenderFactory(): RenderersFactory {
        return DefaultRenderersFactory(requireContext().applicationContext)
            .setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
            .setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                var decoderInfos =
                    MediaCodecSelector.DEFAULT
                        .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                if (MimeTypes.VIDEO_H264 == mimeType) {
                    decoderInfos = ArrayList(decoderInfos)
                    decoderInfos.reverse()
                }
                decoderInfos
            }
    }

    private fun createMediaFactory(
        headers: Map<String, String>,
        url: Uri
    ): DefaultMediaSourceFactory {
        val dataSourceFactory: DataSource.Factory = if (url.scheme in listOf("http", "https")) {
            // Media3 computes Range for every seek. Page credentials must not follow CDN redirects.
            val ignored = setOf("range", "if-range", "host", "content-length", "accept-encoding",
                "connection", "proxy-authorization", "if-none-match", "if-modified-since")
            val properties = headers.filterKeys { it.lowercase() !in ignored }
            val client = okHttpClient.getProxyOkHttpClient().newBuilder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val response = chain.proceed(request)
                    val start = request.header("Range")?.removePrefix("bytes=")
                        ?.takeIf { it.endsWith("-") }?.dropLast(1)?.toLongOrNull()
                    val length = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    if (response.code != 416 || request.method != "GET" || start == null ||
                        start <= 0 || (length != null && start >= length)
                    ) return@addInterceptor response

                    // Some CDNs reject open-ended ranges. Media3 skips to the offset on a 200.
                    val retry = request.newBuilder().removeHeader("If-Range")
                    when {
                        start <= MAX_LINEAR_SKIP_BYTES -> retry.removeHeader("Range")
                        length != null -> retry.header("Range", "bytes=$start-${length - 1}")
                        else -> return@addInterceptor response
                    }
                    response.close()
                    chain.proceed(retry.build())
                }
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val target = request.url
                    val port = if (url.port >= 0) url.port else if (url.scheme == "https") 443 else 80
                    val sameOrigin = target.host == url.host && target.port == port && target.scheme == url.scheme
                    chain.proceed(if (sameOrigin) request else request.newBuilder()
                        .removeHeader("Cookie").removeHeader("Authorization").build())
                }.build()
            OkHttpDataSource.Factory(client)
                .setDefaultRequestProperties(properties)
        } else {
            DefaultDataSource.Factory(requireContext())
        }

        return DefaultMediaSourceFactory(requireContext()).setDataSourceFactory(dataSourceFactory)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        previousOrientation?.let { outState.putInt(PREVIOUS_ORIENTATION, it) }
    }

    private fun handleClose() {
        videoPlayerViewModel.stop()
        activity?.finish()
    }

    private fun applyFullscreen(fullscreen: Boolean) {
        val host = requireActivity()
        if (fullscreen) {
            if (previousOrientation == null) previousOrientation = host.requestedOrientation
            dataBinding.toolbar.visibility = View.GONE
            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            val orientation = previousOrientation ?: return
            previousOrientation = null
            dataBinding.toolbar.visibility = View.VISIBLE
            host.requestedOrientation = orientation
        }
    }
}
