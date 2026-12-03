package sk.auto.offroadplayer

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.*
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.media.session.MediaButtonReceiver
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.random.Random

class MusicService : Service() {

    companion object {
        const val CHANNEL_ID = "CarPlayerChannel"
        const val NOTIFICATION_ID = 101
        const val ACTION_PLAY_PAUSE = "ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "ACTION_NEXT"
        const val ACTION_PREV = "ACTION_PREV"
        const val ACTION_PAUSE = "ACTION_PAUSE"
        const val ACTION_BT_CONNECTED = "ACTION_BT_CONNECTED"
        const val ACTION_UPDATE_UI = "ACTION_UPDATE_UI"
        const val CROSSFADE_DURATION_MS = 5000
        const val BT_CONNECT_DELAY_MS = 13_000L
        const val BT_RETRY_DELAY_MS = 2_000L
        const val BT_FOCUS_GRACE_MS = 2_000L
        const val ATTENUATED_VOLUME = 0.72f
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    private val binder = LocalBinder()
    private lateinit var mediaSession: MediaSessionCompat
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var activePlayer: MediaPlayer? = null
    private var fadingOutPlayer: MediaPlayer? = null
    private var activeTargetVolume = 1.0f

    private val playlist = mutableListOf<File>()
    private val history = mutableListOf<Int>()
    var currentIndex = -1
    var isShuffle = true
    var currentFolderPath = "/storage/emulated/0/Music"

    private var isCrossfading = false
    private var fadeRunnable: Runnable? = null
    private var ignoreTransientFocusUntilMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                if (SystemClock.elapsedRealtime() < ignoreTransientFocusUntilMs) return@OnAudioFocusChangeListener
                hasAudioFocus = false
                pausePlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (SystemClock.elapsedRealtime() < ignoreTransientFocusUntilMs) return@OnAudioFocusChangeListener
                hasAudioFocus = false
                activePlayer?.pause()
                fadingOutPlayer?.pause()
                updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                sendUiUpdate()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    val duckVol = activeTargetVolume * 0.25f
                    activePlayer?.setVolume(duckVol, duckVol)
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                try {
                    activePlayer?.setVolume(activeTargetVolume, activeTargetVolume)
                } catch (_: Exception) {}
            }
        }
    }

    private fun dispatchMediaPlayKey() {
        try {
            val am = audioManager ?: return
            val now = SystemClock.uptimeMillis()
            val downEvent = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            val upEvent = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            am.dispatchMediaKeyEvent(downEvent)
            am.dispatchMediaKeyEvent(upEvent)
        } catch (_: Exception) {}
    }

    private val btRetryRunnable = Runnable {
        if (activePlayer != null && activePlayer?.isPlaying != true) {
            ignoreTransientFocusUntilMs = SystemClock.elapsedRealtime() + BT_FOCUS_GRACE_MS
            resumeOrStart()
            dispatchMediaPlayKey()
        }
    }

    private val btConnectRunnable = Runnable {
        isShuffle = true
        savePrefs()
        ignoreTransientFocusUntilMs = SystemClock.elapsedRealtime() + BT_FOCUS_GRACE_MS
        if (playlist.isEmpty()) loadSongsFromFolder(File(currentFolderPath))
        if (activePlayer?.isPlaying != true) {
            if (currentIndex == -1 && playlist.isNotEmpty()) {
                playSongAt(Random.nextInt(playlist.size), useCrossfade = false)
            } else {
                resumeOrStart()
            }
        }
        dispatchMediaPlayKey()
        handler.removeCallbacks(btRetryRunnable)
        handler.postDelayed(btRetryRunnable, BT_RETRY_DELAY_MS)
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            activePlayer?.let { player ->
                try {
                    if (player.isPlaying) {
                        val pos = player.currentPosition
                        val dur = player.duration
                        if (dur > CROSSFADE_DURATION_MS * 2 && !isCrossfading && (dur - pos) <= CROSSFADE_DURATION_MS) {
                            startCrossfadeToNext()
                        }
                        sendUiUpdate()
                    }
                } catch (_: Exception) {}
            }
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        initMediaSession()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarPlayer::WakeLock")
        wakeLock?.acquire()

        val prefs = getSharedPreferences("CarPlayerPrefs", Context.MODE_PRIVATE)
        currentFolderPath = prefs.getString("folder_path", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath) ?: "/storage/emulated/0/Music"
        isShuffle = prefs.getBoolean("shuffle", true)

        loadSongsFromFolder(File(currentFolderPath))
        startForeground(NOTIFICATION_ID, buildNotification("Pripravený", "Car Audio Player"))
        handler.post(progressRunnable)
    }

    private fun requestAudioFocusIfNeeded(): Boolean {
        val am = audioManager ?: return true
        if (hasAudioFocus) return true

        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener, handler)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        hasAudioFocus = granted
        return granted
    }

    private fun abandonAudioFocusIfNeeded() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (_: Exception) {}
        hasAudioFocus = false
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "CarPlayerSession").apply {
            setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { resumeOrStart() }
                override fun onPause() { pausePlayback() }
                override fun onSkipToNext() { playNext(useCrossfade = false) }
                override fun onSkipToPrevious() { playPrevious() }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext(useCrossfade = false)
            ACTION_PREV -> playPrevious()
            ACTION_PAUSE -> pausePlayback()
            ACTION_BT_CONNECTED -> {
                handler.removeCallbacks(btConnectRunnable)
                handler.removeCallbacks(btRetryRunnable)
                handler.postDelayed(btConnectRunnable, BT_CONNECT_DELAY_MS)
            }
        }
        return START_STICKY
    }

    fun loadSongsFromFolder(folder: File) {
        currentFolderPath = folder.absolutePath
        savePrefs()
        playlist.clear()
        history.clear()
        currentIndex = -1

        if (folder.exists() && folder.isDirectory) {
            val supported = listOf("mp3", "m4a", "aac", "flac", "wav", "ogg")
            folder.walkTopDown().maxDepth(4).forEach { file ->
                if (file.isFile && file.extension.lowercase() in supported) {
                    playlist.add(file)
                }
            }
            playlist.sortBy { it.name.lowercase() }
        }
        sendUiUpdate()
    }

    private fun computeTrackVolume(file: File): Float {
        var bitrate = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let {
                bitrate = it
            }
        } catch (_: Exception) {
        } finally {
            retriever.release()
        }

        var peakRatio = 0.0
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val buffer = ByteBuffer.allocate(64 * 1024)
                    var samplesRead = 0
                    var sumNorm = 0.0
                    while (samplesRead < 25) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size <= 0) break
                        var localMax = 0
                        for (bIndex in 0 until size) {
                            val v = abs(buffer.get(bIndex).toInt())
                            if (v > localMax) localMax = v
                        }
                        sumNorm += (localMax / 128.0)
                        samplesRead++
                        if (!extractor.advance()) break
                    }
                    if (samplesRead > 0) {
                        peakRatio = sumNorm / samplesRead
                    }
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            extractor.release()
        }

        val isLoud = (peakRatio > 0.88 && bitrate >= 192_000) || peakRatio > 0.96
        return if (isLoud) ATTENUATED_VOLUME else 1.0f
    }

    fun playSongAt(index: Int, useCrossfade: Boolean) {
        if (playlist.isEmpty() || index !in playlist.indices) return

        handler.removeCallbacks(btConnectRunnable)
        handler.removeCallbacks(btRetryRunnable)
        fadeRunnable?.let { handler.removeCallbacks(it) }
        fadeRunnable = null

        requestAudioFocusIfNeeded()

        if (currentIndex != -1 && currentIndex != index) {
            history.add(currentIndex)
        }
        currentIndex = index
        val file = playlist[currentIndex]
        val targetVolume = computeTrackVolume(file)

        val newPlayer = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            setDataSource(file.absolutePath)
            prepare()
            setOnCompletionListener {
                if (!isCrossfading) {
                    playNext(useCrossfade = false)
                }
            }
        }

        if (useCrossfade && activePlayer != null && activePlayer!!.isPlaying) {
            isCrossfading = true
            fadingOutPlayer?.release()
            fadingOutPlayer = activePlayer
            val oldStartVolume = activeTargetVolume
            activePlayer = newPlayer
            activeTargetVolume = targetVolume

            newPlayer.setVolume(0f, 0f)
            newPlayer.start()
            runCrossfadeAnimation(fadingOutPlayer!!, oldStartVolume, newPlayer, targetVolume)
        } else {
            fadingOutPlayer?.release()
            fadingOutPlayer = null
            activePlayer?.release()
            activePlayer = newPlayer
            activeTargetVolume = targetVolume
            isCrossfading = false
            newPlayer.setVolume(targetVolume, targetVolume)
            newPlayer.start()
        }

        updateMediaMetadata(file)
        updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
        sendUiUpdate()
    }

    private fun runCrossfadeAnimation(
        oldP: MediaPlayer,
        oldMaxVolume: Float,
        newP: MediaPlayer,
        newMaxVolume: Float
    ) {
        val steps = 50
        val stepInterval = CROSSFADE_DURATION_MS / steps.toLong()
        var currentStep = 0

        val runnable = object : Runnable {
            override fun run() {
                currentStep++
                val ratio = currentStep.toFloat() / steps.toFloat()
                try {
                    val newVol = newMaxVolume * ratio
                    val oldVol = oldMaxVolume * (1f - ratio)
                    newP.setVolume(newVol, newVol)
                    oldP.setVolume(oldVol, oldVol)
                } catch (_: Exception) {}

                if (currentStep < steps) {
                    handler.postDelayed(this, stepInterval)
                } else {
                    try {
                        oldP.stop()
                        oldP.release()
                    } catch (_: Exception) {}
                    fadingOutPlayer = null
                    isCrossfading = false
                    fadeRunnable = null
                }
            }
        }
        fadeRunnable = runnable
        handler.post(runnable)
    }

    private fun startCrossfadeToNext() {
        val nextIdx = pickNextIndex()
        if (nextIdx != -1) {
            playSongAt(nextIdx, useCrossfade = true)
        }
    }

    private fun pickNextIndex(): Int {
        if (playlist.isEmpty()) return -1
        if (playlist.size == 1) return 0
        if (!isShuffle) return (currentIndex + 1) % playlist.size
        var candidate = Random.nextInt(playlist.size - 1)
        if (candidate >= currentIndex) candidate++
        return candidate
    }

    fun playNext(useCrossfade: Boolean = false) {
        val nextIndex = pickNextIndex()
        if (nextIndex != -1) {
            playSongAt(nextIndex, useCrossfade)
        }
    }

    fun playPrevious() {
        if (playlist.isEmpty()) return
        if ((activePlayer?.currentPosition ?: 0) > 4000) {
            activePlayer?.seekTo(0)
            return
        }
        if (history.isNotEmpty()) {
            val prevIdx = history.removeAt(history.size - 1)
            currentIndex = -1
            playSongAt(prevIdx, useCrossfade = false)
        } else {
            val prevIdx = if (currentIndex - 1 < 0) playlist.size - 1 else currentIndex - 1
            playSongAt(prevIdx, useCrossfade = false)
        }
    }

    fun togglePlayPause() {
        if (activePlayer?.isPlaying == true) {
            pausePlayback()
        } else {
            resumeOrStart()
        }
    }

    fun resumeOrStart() {
        handler.removeCallbacks(btConnectRunnable)
        handler.removeCallbacks(btRetryRunnable)
        requestAudioFocusIfNeeded()

        if (activePlayer != null) {
            activePlayer?.setVolume(activeTargetVolume, activeTargetVolume)
            activePlayer?.start()
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
            sendUiUpdate()
        } else if (playlist.isNotEmpty()) {
            val startIdx = if (isShuffle) Random.nextInt(playlist.size) else 0
            playSongAt(startIdx, useCrossfade = false)
        }
    }

    fun pausePlayback() {
        ignoreTransientFocusUntilMs = 0L
        handler.removeCallbacks(btConnectRunnable)
        handler.removeCallbacks(btRetryRunnable)
        activePlayer?.pause()
        fadingOutPlayer?.pause()
        abandonAudioFocusIfNeeded()
        updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
        sendUiUpdate()
    }

    fun seekTo(positionMs: Int) {
        activePlayer?.seekTo(positionMs)
        sendUiUpdate()
    }

    fun toggleShuffle(): Boolean {
        isShuffle = !isShuffle
        savePrefs()
        sendUiUpdate()
        return isShuffle
    }

    fun deleteCurrentSong(): Boolean {
        if (currentIndex !in playlist.indices) return false
        val fileToDelete = playlist[currentIndex]

        try {
            activePlayer?.stop()
            activePlayer?.release()
            activePlayer = null
        } catch (_: Exception) {}

        val deleted = fileToDelete.delete()
        if (deleted) {
            playlist.removeAt(currentIndex)
            if (playlist.isNotEmpty()) {
                val nextIdx = if (isShuffle) Random.nextInt(playlist.size) else (currentIndex % playlist.size)
                currentIndex = -1
                playSongAt(nextIdx, useCrossfade = false)
            } else {
                currentIndex = -1
                sendUiUpdate()
            }
        }
        return deleted
    }

    fun getCurrentTrackInfo(): Triple<String, String, Boolean> {
        if (currentIndex !in playlist.indices) {
            return Triple("Žiadna skladba", "Vyber zložku s hudbou", false)
        }
        val file = playlist[currentIndex]
        val retriever = MediaMetadataRetriever()
        var title = file.nameWithoutExtension
        var artist = "Neznámy interpret"
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.let {
                if (it.isNotBlank()) title = it
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.let {
                if (it.isNotBlank()) artist = it
            }
        } catch (_: Exception) {
        } finally {
            retriever.release()
        }
        return Triple(title, artist, activePlayer?.isPlaying == true)
    }

    fun getProgress(): Pair<Int, Int> {
        val pos = try { activePlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }
        val dur = try { activePlayer?.duration ?: 0 } catch (_: Exception) { 0 }
        return Pair(pos, dur)
    }

    private fun updateMediaMetadata(file: File) {
        val info = getCurrentTrackInfo()
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, info.first)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, info.second)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (activePlayer?.duration ?: 0).toLong())
            .build()
        mediaSession.setMetadata(metadata)

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(info.first, info.second))
    }

    private fun updatePlaybackState(state: Int) {
        val pos = (activePlayer?.currentPosition ?: 0).toLong()
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(state, pos, 1.0f)
            .build()
        mediaSession.setPlaybackState(playbackState)
    }

    private fun buildNotification(title: String, artist: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Car Audio Prehrávač", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun savePrefs() {
        getSharedPreferences("CarPlayerPrefs", Context.MODE_PRIVATE).edit()
            .putString("folder_path", currentFolderPath)
            .putBoolean("shuffle", isShuffle)
            .apply()
    }

    private fun sendUiUpdate() {
        sendBroadcast(Intent(ACTION_UPDATE_UI))
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacks(btConnectRunnable)
        handler.removeCallbacks(btRetryRunnable)
        fadeRunnable?.let { handler.removeCallbacks(it) }
        abandonAudioFocusIfNeeded()
        activePlayer?.release()
        fadingOutPlayer?.release()
        mediaSession.release()
        wakeLock?.release()
        super.onDestroy()
    }
}
