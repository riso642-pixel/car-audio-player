package sk.auto.offroadplayer

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var musicService: MusicService? = null
    private var isBound = false

    private lateinit var btnSelectFolder: Button
    private lateinit var btnShuffle: Button
    private lateinit var tvFolderPath: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvArtist: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrentTime: TextView
    private lateinit var tvTotalTime: TextView
    private lateinit var btnPrev: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnNext: Button
    private lateinit var btnDelete: Button

    private var isUserSeeking = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as MusicService.LocalBinder
            musicService = binder.getService()
            isBound = true
            updateUi()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
        }
    }

    private val uiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        checkPermissions()

        val serviceIntent = Intent(this, MusicService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun initViews() {
        btnSelectFolder = findViewById(R.id.btnSelectFolder)
        btnShuffle = findViewById(R.id.btnShuffle)
        tvFolderPath = findViewById(R.id.tvFolderPath)
        tvTitle = findViewById(R.id.tvTitle)
        tvArtist = findViewById(R.id.tvArtist)
        seekBar = findViewById(R.id.seekBar)
        tvCurrentTime = findViewById(R.id.tvCurrentTime)
        tvTotalTime = findViewById(R.id.tvTotalTime)
        btnPrev = findViewById(R.id.btnPrev)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnNext = findViewById(R.id.btnNext)
        btnDelete = findViewById(R.id.btnDelete)

        tvTitle.isSelected = true

        btnSelectFolder.setOnClickListener { showFolderPickerDialog() }

        btnShuffle.setOnClickListener {
            musicService?.let {
                it.toggleShuffle()
                updateUi()
            }
        }

        btnPrev.setOnClickListener { musicService?.playPrevious() }
        btnPlayPause.setOnClickListener { musicService?.togglePlayPause() }
        btnNext.setOnClickListener { musicService?.playNext(useCrossfade = false) }

        btnDelete.setOnClickListener { confirmDeleteSong() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) tvCurrentTime.text = formatTime(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { isUserSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isUserSeeking = false
                sb?.let { musicService?.seekTo(it.progress) }
            }
        })
    }

    private fun showFolderPickerDialog() {
        val root = Environment.getExternalStorageDirectory()
        val folders = mutableListOf<File>()
        folders.add(root)
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.let {
            folders.addAll(it.sortedBy { f -> f.name.lowercase() })
        }
        val musicDir = File(root, "Music")
        if (musicDir.exists()) {
            musicDir.listFiles()?.filter { it.isDirectory }?.let {
                folders.addAll(it.sortedBy { f -> f.name.lowercase() })
            }
        }

        val names = folders.map { it.absolutePath.replace(root.absolutePath, "").ifEmpty { "/ (Vnútorná pamäť)" } }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Vyber zložku s hudbou")
            .setItems(names) { _, which ->
                val selected = folders[which]
                musicService?.loadSongsFromFolder(selected)
                musicService?.playNext(useCrossfade = false)
                updateUi()
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    private fun confirmDeleteSong() {
        val trackTitle = musicService?.getCurrentTrackInfo()?.first ?: return
        if (musicService?.currentIndex == -1) return

        AlertDialog.Builder(this)
            .setTitle("Naozaj vymazať skladbu?")
            .setMessage("Súbor \"$trackTitle\" bude natrvalo odstránený z úložiska.")
            .setPositiveButton("ÁNO") { _, _ ->
                val ok = musicService?.deleteCurrentSong() ?: false
                if (ok) {
                    Toast.makeText(this, "Skladba vymazaná", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Nepodarilo sa vymazať súbor", Toast.LENGTH_SHORT).show()
                }
                updateUi()
            }
            .setNegativeButton("NIE", null)
            .show()
    }

    private fun updateUi() {
        val service = musicService ?: return
        val (title, artist, isPlaying) = service.getCurrentTrackInfo()
        val (pos, dur) = service.getProgress()

        tvTitle.text = title
        tvArtist.text = artist
        tvFolderPath.text = "Zložka: ${service.currentFolderPath}"
        btnPlayPause.text = if (isPlaying) "⏸" else "▶"

        if (service.isShuffle) {
            btnShuffle.text = "🔀 SHUFFLE: ZAP"
            btnShuffle.setBackgroundColor(Color.parseColor("#FF6D00"))
            btnShuffle.setTextColor(Color.BLACK)
        } else {
            btnShuffle.text = "➡ SHUFFLE: VYP"
            btnShuffle.setBackgroundColor(Color.parseColor("#262626"))
            btnShuffle.setTextColor(Color.WHITE)
        }

        if (!isUserSeeking && dur > 0) {
            seekBar.max = dur
            seekBar.progress = pos
            tvCurrentTime.text = formatTime(pos)
            tvTotalTime.text = formatTime(dur)
        }
    }

    private fun formatTime(ms: Int): String {
        val totalSeconds = ms / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }

    private fun checkPermissions() {
        val perms = arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        if (perms.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, perms, 100)
        }
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(uiReceiver, IntentFilter(MusicService.ACTION_UPDATE_UI))
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(uiReceiver)
    }

    override fun onDestroy() {
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        super.onDestroy()
    }
}
