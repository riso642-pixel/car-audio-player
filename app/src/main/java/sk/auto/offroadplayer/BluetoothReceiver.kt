package sk.auto.offroadplayer

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            if (state == BluetoothProfile.STATE_CONNECTED) {
                val serviceIntent = Intent(context, MusicService::class.java).apply {
                    this.action = MusicService.ACTION_BT_CONNECTED
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                val serviceIntent = Intent(context, MusicService::class.java).apply {
                    this.action = MusicService.ACTION_PAUSE
                }
                context.startService(serviceIntent)
            }
        }
    }
}
