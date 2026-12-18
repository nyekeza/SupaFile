package com.supafile.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.ExternalOpen
import java.io.File

/**
 * Built-in audio and video player with folder playlist stepping, playback speed control,
 * encrypted Vault streaming, and automatic position resume.
 */
class MediaActivity : AppCompatActivity(), com.supafile.app.util.NoticeHost {

    private lateinit var root: View
    private lateinit var videoView: VideoView
    private lateinit var blockAudio: View
    private lateinit var videoControls: View
    private lateinit var seekAudio: com.google.android.material.slider.Slider
    private lateinit var seekVideo: com.google.android.material.slider.Slider
    private lateinit var btnAudioPlay: View
    private lateinit var btnVideoPlay: View
    private lateinit var iconAudioPlay: ImageView
    private lateinit var iconVideoPlay: ImageView
    private lateinit var textAudioPosition: TextView
    private lateinit var textAudioDuration: TextView
    private lateinit var textVideoPosition: TextView
    private lateinit var textVideoDuration: TextView
    private lateinit var textAudioTitle: TextView
    private lateinit var textAudioArtist: TextView
    private lateinit var imageAlbum: ImageView
    private var bar: ViewerChrome? = null

    private var forcedLandscape = false
    private lateinit var item: FileItem
    private var playlist: List<FileItem> = emptyList()
    private var index = 0
    private var isAudio = false
    private var prepared = false
    private var dragging = false
    private var player: MediaPlayer? = null
    private var audioPlayer: MediaPlayer? = null
    private var vaultVideoPlayer: MediaPlayer? = null
    private var activeVaultDataSource: MediaDataSource? = null
    private var vaultMode: Boolean = false
    private var vaultEntryId: String? = null
    private var playbackSpeed: Float = 1.0f

    private val ticker = Handler(Looper.getMainLooper())
    private val main = Handler(Looper.getMainLooper())

    private fun currentPosMs(): Int = runCatching {
        when {
            isAudio -> audioPlayer?.currentPosition ?: 0
            vaultVideoPlayer != null -> vaultVideoPlayer?.currentPosition ?: 0
            else -> videoView.currentPosition
        }
    }.getOrDefault(0)

    private fun durationMs(): Int = runCatching {
        when {
            isAudio -> audioPlayer?.duration ?: 0
            vaultVideoPlayer != null -> vaultVideoPlayer?.duration ?: 0
            else -> videoView.duration
        }
    }.getOrDefault(0)

    private fun isCurrentlyPlaying(): Boolean = prepared && runCatching {
        when {
            isAudio -> audioPlayer?.isPlaying == true
            vaultVideoPlayer != null -> vaultVideoPlayer?.isPlaying == true
            else -> videoView.isPlaying
        }
    }.getOrDefault(false)

    private fun seekToMs(ms: Int) {
        if (!prepared) return
        runCatching {
            when {
                isAudio -> audioPlayer?.seekTo(ms)
                vaultVideoPlayer != null -> vaultVideoPlayer?.seekTo(ms)
                else -> videoView.seekTo(ms)
            }
        }
    }

    private fun applySpeedToActivePlayer() {
        val active = if (isAudio) audioPlayer else player
        if (active != null && prepared) {
            runCatching {
                val wasPlaying = active.isPlaying
                active.playbackParams = active.playbackParams.setSpeed(playbackSpeed)
                if (!wasPlaying) active.pause()
            }
        }
    }

    private fun setSliderState(
        slider: com.google.android.material.slider.Slider,
        posMs: Int,
        durMs: Int
    ) {
        val safeMax = durMs.coerceAtLeast(1).toFloat()
        val safeVal = posMs.toFloat().coerceIn(0f, safeMax)
        if (safeMax < slider.value) {
            slider.value = safeVal
            slider.valueTo = safeMax
        } else {
            if (slider.valueTo != safeMax) slider.valueTo = safeMax
            slider.value = safeVal
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (prepared && !dragging) {
                val pos = currentPosMs()
                val dur = durationMs()
                if (dur > 0) {
                    val seek = if (isAudio) seekAudio else seekVideo
                    setSliderState(seek, pos, dur)
                    if (isAudio) textAudioDuration.text = formatTime(dur)
                    else textVideoDuration.text = formatTime(dur)
                }
                if (isAudio) textAudioPosition.text = formatTime(pos)
                else textVideoPosition.text = formatTime(pos)
                paintPlay()
            }
            ticker.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The accent the user picked, applied before the first frame.
        val themePrefs = com.supafile.app.util.AppPrefs(this)
        com.supafile.app.util.ThemeHelper.applyTheme(this, themePrefs)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_media)
        com.supafile.app.util.ThemeHelper.applySystemBars(this, themePrefs)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME) ?: File(path).name
        vaultMode = intent.getBooleanExtra(EXTRA_VAULT_MODE, false)
        vaultEntryId = intent.getStringExtra(EXTRA_VAULT_ENTRY_ID)
        if (vaultMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val sizeHint = intent.getLongExtra(EXTRA_VAULT_SIZE, 0L)
        item = if (vaultMode) {
            FileItem(
                name = name,
                path = path.ifEmpty { "vault://$vaultEntryId/$name" },
                isDirectory = false,
                size = sizeHint,
                lastModified = System.currentTimeMillis(),
                extension = FileItem.extensionOf(name)
            )
        } else {
            FileItem.fromFile(File(path)).copy(name = name)
        }

        root = findViewById(R.id.media_root)
        videoView = findViewById(R.id.video_view)
        blockAudio = findViewById(R.id.block_audio)
        videoControls = findViewById(R.id.video_controls)
        seekAudio = findViewById(R.id.seek_audio)
        seekVideo = findViewById(R.id.seek_video)
        btnAudioPlay = findViewById(R.id.btn_audio_play)
        btnVideoPlay = findViewById(R.id.btn_video_play)
        iconAudioPlay = findViewById(R.id.icon_audio_play)
        iconVideoPlay = findViewById(R.id.icon_video_play)
        textAudioPosition = findViewById(R.id.text_audio_position)
        textAudioDuration = findViewById(R.id.text_audio_duration)
        textVideoPosition = findViewById(R.id.text_video_position)
        textVideoDuration = findViewById(R.id.text_video_duration)
        textAudioTitle = findViewById(R.id.text_audio_title)
        textAudioArtist = findViewById(R.id.text_audio_artist)
        imageAlbum = findViewById(R.id.image_album)

        val isVideo = FileUtils.categoryOf(item) == Category.VIDEOS
        isAudio = !isVideo
        if (isAudio) {
            videoView.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        blockAudio.visibility = if (isAudio) View.VISIBLE else View.GONE
        // Video opens clean: no control rows over the picture until the user taps.
        videoControls.visibility = View.GONE

        // The viewer bar clears the status bar itself; blockAudio clears the top
        // viewer bar and the bottom navigation bar so album art stays centered.
        val controlsBase = videoControls.paddingBottom
        val topBarClearance = (64 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            videoControls.setPadding(
                videoControls.paddingLeft,
                videoControls.paddingTop,
                videoControls.paddingRight,
                controlsBase + bars.bottom
            )
            blockAudio.setPadding(
                blockAudio.paddingLeft,
                bars.top + topBarClearance,
                blockAudio.paddingRight,
                bars.bottom
            )
            insets
        }

        immersive()
        if (vaultMode) {
            playlist = listOf(item)
            index = 0
        } else {
            buildPlaylist()
        }
        wireChrome()
        wireTransport()

        if (!vaultMode && (path.isEmpty() || !File(path).exists())) {
            noPlayer()
            return
        }
        if (vaultMode && vaultEntryId.isNullOrBlank()) {
            finish()
            return
        }
        load(item)
    }

    // ------------------------------------------------------------------ loading

    /** Other audio (or other video) in the same folder, matching Browse sort order. */
    private fun buildPlaylist() {
        val here = File(item.path)
        val wanted = if (isAudio) Category.AUDIO else Category.VIDEOS
        playlist = ViewerChrome.listFolderSiblings(here, AppPrefs(this), wanted)
            .ifEmpty { listOf(item) }
        index = playlist.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
    }

    private fun closeActiveVaultStream() {
        runCatching { vaultVideoPlayer?.stop() }
        runCatching { vaultVideoPlayer?.release() }
        vaultVideoPlayer = null
        runCatching { activeVaultDataSource?.close() }
        activeVaultDataSource = null
    }

    private fun load(next: FileItem) {
        item = next
        prepared = false
        player = null
        closeActiveVaultStream()
        seekAudio.value = 0f
        seekVideo.value = 0f
        textAudioPosition.text = formatTime(0)
        textVideoPosition.text = formatTime(0)

        if (isAudio) {
            loadMetadata(next)
            runCatching { audioPlayer?.reset() }
            runCatching { audioPlayer?.release() }
            audioPlayer = null
            val mp = MediaPlayer()
            audioPlayer = mp
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                val vId = vaultEntryId
                if (vaultMode && !vId.isNullOrBlank()) {
                    val ds = VaultManager.openMediaDataSource(applicationContext, vId)
                        ?: run { finish(); return }
                    activeVaultDataSource = ds
                    mp.setDataSource(ds)
                } else {
                    mp.setDataSource(next.path)
                }
                mp.setOnPreparedListener { readyMp ->
                    player = readyMp
                    prepared = true
                    readyMp.setVolume(1f, 1f)
                    val dur = runCatching { readyMp.duration }.getOrDefault(0)
                    if (dur > 0) {
                        setSliderState(seekAudio, 0, dur)
                        textAudioDuration.text = formatTime(dur)
                        if (!vaultMode) {
                            val savedSec = ReadingHub.getProgress(applicationContext, next.path)?.position ?: 0
                            val savedMs = savedSec * 1000
                            if (savedMs in 5_000..(dur - 5_000)) readyMp.seekTo(savedMs)
                        }
                    }
                    readyMp.start()
                    if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
                    paintPlay()
                }
                mp.setOnCompletionListener {
                    if (!vaultMode) ReadingHub.clearProgress(applicationContext, next.path)
                    paintPlay()
                    seekAudio.value = 0f
                    textAudioPosition.text = formatTime(0)
                }
                mp.setOnErrorListener { _, _, _ ->
                    noPlayer()
                    true
                }
                mp.prepareAsync()
            } catch (_: Exception) {
                noPlayer()
                return
            }
            ticker.removeCallbacks(tick)
            tick.run()
            return
        }

        // Video: zero-disk encrypted MediaDataSource stream when opened from Private Vault
        bar?.title?.text = next.name
        val vId = vaultEntryId
        if (vaultMode && !vId.isNullOrBlank()) {
            val ds = VaultManager.openMediaDataSource(applicationContext, vId)
                ?: run { finish(); return }
            activeVaultDataSource = ds
            val mp = MediaPlayer()
            vaultVideoPlayer = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setDataSource(ds)
            mp.setOnVideoSizeChangedListener { _, vw, vh ->
                if (vw > 0 && vh > 0) {
                    val parentView = videoView.parent as? View ?: return@setOnVideoSizeChangedListener
                    val pw = parentView.width
                    val ph = parentView.height
                    if (pw > 0 && ph > 0) {
                        val scale = minOf(pw.toFloat() / vw.toFloat(), ph.toFloat() / vh.toFloat())
                        val lp = videoView.layoutParams
                        lp.width = (vw * scale).toInt().coerceAtLeast(1)
                        lp.height = (vh * scale).toInt().coerceAtLeast(1)
                        videoView.layoutParams = lp
                    }
                }
            }
            mp.setOnPreparedListener { readyMp ->
                player = readyMp
                prepared = true
                readyMp.setVolume(1f, 1f)
                val dur = runCatching { readyMp.duration }.getOrDefault(0)
                if (dur > 0) {
                    setSliderState(seekAudio, 0, dur)
                    setSliderState(seekVideo, 0, dur)
                    textAudioDuration.text = formatTime(dur)
                    textVideoDuration.text = formatTime(dur)
                }
                readyMp.start()
                if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
                paintPlay()
            }
            mp.setOnCompletionListener {
                paintPlay()
                seekAudio.value = 0f
                seekVideo.value = 0f
                textAudioPosition.text = formatTime(0)
                textVideoPosition.text = formatTime(0)
            }
            mp.setOnErrorListener { _, _, _ ->
                finish()
                true
            }
            val holder = videoView.holder
            var prepareStarted = false
            fun attachAndPrepare(h: SurfaceHolder) {
                runCatching { mp.setDisplay(h) }
                if (!prepareStarted) {
                    prepareStarted = true
                    runCatching { mp.prepareAsync() }
                }
            }
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    if (vaultVideoPlayer === mp) attachAndPrepare(h)
                }
                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                override fun surfaceDestroyed(h: SurfaceHolder) {
                    if (vaultVideoPlayer === mp) runCatching { mp.setDisplay(null) }
                }
            })
            if (holder.surface != null && holder.surface.isValid) {
                attachAndPrepare(holder)
            }
            ticker.removeCallbacks(tick)
            tick.run()
            return
        }

        videoView.setVideoPath(next.path)
        videoView.setOnPreparedListener { mp ->
            player = mp
            prepared = true
            mp.setVolume(1f, 1f)
            val dur = runCatching { videoView.duration }.getOrDefault(0)
            if (dur > 0) {
                setSliderState(seekAudio, 0, dur)
                setSliderState(seekVideo, 0, dur)
                textAudioDuration.text = formatTime(dur)
                textVideoDuration.text = formatTime(dur)
                if (!vaultMode) {
                    val savedSec = ReadingHub.getProgress(applicationContext, next.path)?.position ?: 0
                    val savedMs = savedSec * 1000
                    if (savedMs in 5_000..(dur - 5_000)) videoView.seekTo(savedMs)
                }
            }
            videoView.start()
            if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
            paintPlay()
        }
        videoView.setOnCompletionListener {
            if (!vaultMode) ReadingHub.clearProgress(applicationContext, next.path)
            paintPlay()
            seekAudio.value = 0f
            seekVideo.value = 0f
            textAudioPosition.text = formatTime(0)
            textVideoPosition.text = formatTime(0)
        }
        videoView.setOnErrorListener { _, _, _ ->
            noPlayer()
            true
        }
        videoView.start()
        ticker.removeCallbacks(tick); tick.run()
    }

    /**
     * Title, artist and the embedded cover, read off the file itself. Runs on a
     * worker because a large cover decode is not UI work.
     */
    private fun loadMetadata(current: FileItem) {
        textAudioTitle.text = current.name
        bar?.title?.text = current.name
        textAudioArtist.text = getString(R.string.media_unknown_artist)
        val fallbackPad = (64 * resources.displayMetrics.density).toInt()
        imageAlbum.setPadding(fallbackPad, fallbackPad, fallbackPad, fallbackPad)
        imageAlbum.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageAlbum.setImageResource(R.drawable.ic_audio)
        imageAlbum.imageTintList = ColorStateList.valueOf(0x70FFFFFF)
        val path = current.path
        val vId = vaultEntryId
        val isVault = vaultMode && !vId.isNullOrBlank()
        Thread {
            val retriever = MediaMetadataRetriever()
            var metaDs: MediaDataSource? = null
            var title: String? = null
            var artist: String? = null
            var art: Bitmap? = null
            try {
                if (isVault) {
                    metaDs = VaultManager.openMediaDataSource(applicationContext, vId!!)
                    if (metaDs != null) retriever.setDataSource(metaDs)
                } else {
                    retriever.setDataSource(path)
                }
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                val bytes = retriever.embeddedPicture
                if (bytes != null && bytes.isNotEmpty()) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                    while (maxDim / sample > 640) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    art = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
            } catch (e: Exception) {
                // Tags are a bonus; the file name is always there.
            } catch (e: OutOfMemoryError) {
                // A 4000 px cover is not worth the process.
            } finally {
                runCatching { retriever.release() }
                runCatching { metaDs?.close() }
            }
            main.post {
                if (isFinishing || item.path != path) return@post
                textAudioTitle.text = title?.takeIf { it.isNotBlank() } ?: current.name
                bar?.title?.text = textAudioTitle.text
                textAudioArtist.text = artist?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.media_unknown_artist)
                if (art != null) {
                    imageAlbum.setPadding(0, 0, 0, 0)
                    imageAlbum.scaleType = ImageView.ScaleType.CENTER_CROP
                    imageAlbum.imageTintList = null
                    imageAlbum.setImageBitmap(art)
                }
            }
        }.start()
    }

    // -------------------------------------------------------------- chrome + verbs

    private fun wireChrome() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = ExternalOpen.closeViewer(this@MediaActivity)
        })

        val chrome = ViewerChrome.attach(this, findViewById(R.id.media_root), "").also { bar = it }
        if (!vaultMode && TrashViewerActions.contains(this, item)) {
            TrashViewerActions.attach(chrome, this, item)
        } else {
            chrome.shareAction(vaultMode) { item }
            chrome.action(R.drawable.ic_more, getString(R.string.action_more)) { showMore() }
        }

        root.setOnClickListener { toggleChrome() }
    }

    private fun wireTransport() {
        btnAudioPlay.setOnClickListener { togglePlay() }
        btnVideoPlay.setOnClickListener { togglePlay() }
        findViewById<View>(R.id.btn_audio_prev).setOnClickListener { step(-1) }
        findViewById<View>(R.id.btn_video_prev).setOnClickListener { step(-1) }
        findViewById<View>(R.id.btn_audio_next).setOnClickListener { step(1) }
        findViewById<View>(R.id.btn_video_next).setOnClickListener { step(1) }
        findViewById<View>(R.id.btn_video_rotate).setOnClickListener { rotate() }

        val onChange = com.google.android.material.slider.Slider.OnChangeListener {
                slider, value, fromUser ->
            if (!fromUser) return@OnChangeListener
            if (slider.id == R.id.seek_audio) textAudioPosition.text = formatTime(value.toInt())
            else textVideoPosition.text = formatTime(value.toInt())
        }
        val touch = object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {
                dragging = true
            }

            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                dragging = false
                seekToMs(slider.value.toInt())
            }
        }
        seekAudio.addOnChangeListener(onChange)
        seekVideo.addOnChangeListener(onChange)
        seekAudio.addOnSliderTouchListener(touch)
        seekVideo.addOnSliderTouchListener(touch)
    }

    private fun paintPlay() {
        val playing = isCurrentlyPlaying()
        val icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        val desc = getString(if (playing) R.string.action_pause else R.string.action_play)
        iconAudioPlay.setImageResource(icon)
        iconVideoPlay.setImageResource(icon)
        btnAudioPlay.contentDescription = desc
        btnVideoPlay.contentDescription = desc
    }

    private fun togglePlay() {
        if (!prepared) {
            if (!isAudio && vaultVideoPlayer == null) runCatching { videoView.start() }
            return
        }
        if (isAudio) {
            val mp = audioPlayer ?: return
            if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                runCatching { mp.pause() }
            } else {
                runCatching {
                    mp.start()
                    if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
                }
            }
        } else if (vaultVideoPlayer != null) {
            val mp = vaultVideoPlayer ?: return
            if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                runCatching { mp.pause() }
            } else {
                runCatching {
                    mp.start()
                    if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
                }
            }
        } else {
            if (runCatching { videoView.isPlaying }.getOrDefault(false)) videoView.pause()
            else {
                videoView.start()
                if (playbackSpeed != 1.0f) applySpeedToActivePlayer()
            }
        }
        ticker.removeCallbacks(tick); tick.run()
    }

    /** Move through the folder's other media, wrapping at both ends. */
    /** One voice for this screen too — see [com.supafile.app.util.Notify]. */
    override fun showNotice(
        message: String,
        actionLabel: String?,
        error: Boolean,
        topCentered: Boolean,
        iconRes: Int,
        action: (() -> Unit)?
    ) {
        com.supafile.app.util.Notify.showActivityTopNotice(
            activity = this,
            message = message,
            actionLabel = actionLabel,
            error = error,
            iconRes = iconRes,
            action = action
        )
    }

    private fun step(direction: Int) {
        if (playlist.size < 2) {
            com.supafile.app.util.Notify.show(this, getString(R.string.media_nothing_next))
            return
        }
        index = (index + direction + playlist.size) % playlist.size
        load(playlist[index])
    }

    /**
     * One tap turns the video landscape; a second tap hands orientation back to
     * whatever the phone is set to. SENSOR_LANDSCAPE rather than plain
     * LANDSCAPE because it still follows the phone if you flip it the other way,
     * and it works even when the system rotation lock is on.
     */
    private fun rotate() {
        forcedLandscape = !forcedLandscape
        requestedOrientation = if (forcedLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun formatSpeed(speed: Float): String =
        if (speed == speed.toInt().toFloat()) "${speed.toInt()}.0×" else "${speed}×"

    private fun showSpeedPicker() {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val entries = speeds.map { sp ->
            val label = formatSpeed(sp)
            com.supafile.app.ui.SheetMenu.Entry(
                label = label,
                icon = R.drawable.ic_forward,
                checked = playbackSpeed == sp
            ) {
                playbackSpeed = sp
                applySpeedToActivePlayer()
                com.supafile.app.util.Notify.show(
                    this,
                    getString(R.string.msg_playback_speed_set, label)
                )
            }
        }
        com.supafile.app.ui.SheetMenu.show(
            this,
            getString(R.string.media_playback_speed, formatSpeed(playbackSpeed)),
            entries
        )
    }

    private fun showMore() {
        val current = item
        val speedEntry = SheetMenu.Entry(
            label = getString(R.string.media_playback_speed, formatSpeed(playbackSpeed)),
            icon = R.drawable.ic_forward
        ) {
            showSpeedPicker()
        }
        ViewerChrome.showDocumentMoreMenu(
            activity = this,
            item = current,
            vaultMode = vaultMode,
            extraTopEntries = listOf(speedEntry),
            onBeforeTrash = {
                prepared = false
                runCatching { audioPlayer?.stop() }
                runCatching { audioPlayer?.release() }
                audioPlayer = null
                runCatching { videoView.stopPlayback() }
            },
            onTrashFailed = {
                load(current)
            },
            onDeleted = {
                com.supafile.app.util.Notify.show(this, getString(R.string.msg_moved_to_trash))
                playlist = playlist.filter { it.path != current.path }
                if (playlist.isEmpty()) {
                    finish()
                } else {
                    index = index.coerceAtMost(playlist.size - 1)
                    load(playlist[index])
                }
            }
        )
    }

    private fun noPlayer() {
        prepared = false
        if (vaultMode) {
            com.supafile.app.util.Notify.show(this, getString(R.string.media_cannot_play), error = true)
            finish()
            return
        }
        runCatching {
            val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
            if (path.isNotEmpty()) {
                com.supafile.app.util.Notify.show(this, getString(R.string.media_cannot_play), error = true)
                FileOps.open(
                    this,
                    FileItem(
                        name = File(path).name,
                        path = path,
                        isDirectory = false,
                        size = File(path).length(),
                        lastModified = File(path).lastModified()
                    )
                )
                finish()
            }
        }
    }

    // ------------------------------------------------------------------ chrome

    private fun toggleChrome() {
        val chrome = bar ?: return
        val hiding = !chrome.isScrollHidden
        chrome.setScrollHidden(hidden = hiding, animate = true)
        if (isAudio) {
            blockAudio.visibility = View.VISIBLE
        } else {
            videoControls.visibility = if (hiding) View.GONE else View.VISIBLE
        }
        if (hiding) {
            WindowInsetsControllerCompat(window, root).hide(WindowInsetsCompat.Type.systemBars())
        } else {
            WindowInsetsControllerCompat(window, root).show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun immersive() {
        if (isAudio) return
        WindowInsetsControllerCompat(window, root).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun formatTime(ms: Int): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    override fun onResume() {
        super.onResume()
        if (prepared) {
            ticker.removeCallbacks(tick)
            tick.run()
            paintPlay()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!vaultMode && prepared && ::item.isInitialized && File(item.path).isFile) {
            val durSec = durationMs() / 1000
            val posSec = currentPosMs() / 1000
            if (durSec > 15) {
                ReadingHub.saveProgress(applicationContext, item.path, posSec, durSec, ReadingHub.Kind.MEDIA)
            }
        }
        runCatching {
            if (prepared) {
                when {
                    isAudio -> audioPlayer?.pause()
                    vaultVideoPlayer != null -> vaultVideoPlayer?.pause()
                    else -> videoView.pause()
                }
            }
        }
        paintPlay()
    }

    override fun onStop() {
        super.onStop()
        if (vaultMode && !isChangingConfigurations && !isFinishing) {
            VaultManager.launchingInternalVaultViewer = false
            com.supafile.app.util.BiometricAuth.invalidateSession()
            finish()
        }
    }

    override fun onDestroy() {
        ticker.removeCallbacksAndMessages(null)
        main.removeCallbacksAndMessages(null)
        runCatching { audioPlayer?.stop() }
        runCatching { audioPlayer?.release() }
        audioPlayer = null
        closeActiveVaultStream()
        runCatching { videoView.stopPlayback() }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_VAULT_MODE = "vault_mode"
        private const val EXTRA_VAULT_ENTRY_ID = "vault_entry_id"
        private const val EXTRA_VAULT_SIZE = "vault_size"

        fun open(context: Context, item: FileItem, externalSession: Boolean = false) {
            val intent = Intent(context, MediaActivity::class.java)
                .putExtra(EXTRA_PATH, item.path)
                .putExtra(EXTRA_NAME, item.name)
                .putExtra(ExternalOpen.EXTRA_EXTERNAL_SESSION, externalSession)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun openFromVault(context: Context, entry: VaultManager.Entry) {
            VaultManager.launchingInternalVaultViewer = true
            val intent = Intent(context, MediaActivity::class.java)
                .putExtra(EXTRA_VAULT_MODE, true)
                .putExtra(EXTRA_VAULT_ENTRY_ID, entry.id)
                .putExtra(EXTRA_VAULT_SIZE, entry.size)
                .putExtra(EXTRA_NAME, entry.originalName)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}

