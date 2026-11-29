package sk.auto.offroadplayer

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.*
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.session.MediaButtonReceiver
import java.io.File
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
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    private val binder = LocalBinder()
    private lateinit var mediaSession: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null

    private var activePlayer: MediaPlayer? = null
    private var fadingOutPlayer: MediaPlayer? = null

    private val playlist = mutableListOf<File>()
    private val history = mutableListOf<Int>()
    var currentIndex = -1
    var isShuffle = true
    var currentFolderPath = "/storage/emulated/0/Music"

    private var isCrossfading = false
    private val handler = Handler(Looper.getMainLooper())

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
                isShuffle = true
                savePrefs()
                if (playlist.isEmpty()) loadSongsFromFolder(File(currentFolderPath))
                if (activePlayer?.isPlaying != true) {
                    if (currentIndex == -1 && playlist.isNotEmpty()) {
                        playSongAt(Random.nextInt(playlist.size), useCrossfade = false)
                    } else {
                        resumeOrStart()
                    }
                }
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

    fun playSongAt(index: Int, useCrossfade: Boolean) {
        if (playlist.isEmpty() || index !in playlist.indices) return

        if (currentIndex != -1 && currentIndex != index) {
            history.add(currentIndex)
        }
        currentIndex = index
        val file = playlist[currentIndex]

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
            activePlayer = newPlayer

            newPlayer.setVolume(0f, 0f)
            newPlayer.start()
            runCrossfadeAnimation(fadingOutPlayer!!, newPlayer)
        } else {
            fadingOutPlayer?.release()
            fadingOutPlayer = null
            activePlayer?.release()
            activePlayer = newPlayer
            isCrossfading = false
            newPlayer.setVolume(1f, 1f)
            newPlayer.start()
        }

        updateMediaMetadata(file)
        updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
        sendUiUpdate()
    }

    private fun runCrossfadeAnimation(oldP: MediaPlayer, newP: MediaPlayer) {
        val steps = 50
        val stepInterval = CROSSFADE_DURATION_MS / steps.toLong()
        var currentStep = 0

        val fadeRunnable = object : Runnable {
            override fun run() {
                currentStep++
                val ratio = currentStep.toFloat() / steps.toFloat()
                try {
                    newP.setVolume(ratio, ratio)
                    oldP.setVolume(1f - ratio, 1f - ratio)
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
                }
            }
        }
        handler.post(fadeRunnable)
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
        if (activePlayer != null) {
            activePlayer?.start()
            updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
            sendUiUpdate()
        } else if (playlist.isNotEmpty()) {
            val startIdx = if (isShuffle) Random.nextInt(playlist.size) else 0
            playSongAt(startIdx, useCrossfade = false)
        }
    }

    fun pausePlayback() {
        activePlayer?.pause()
        fadingOutPlayer?.pause()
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
        activePlayer?.release()
        fadingOutPlayer?.release()
        mediaSession.release()
        wakeLock?.release()
        super.onDestroy()
    }
}
