package sk.auto.offroadplayer

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        when (action) {
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    notifyBtConnected(context)
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    notifyBtDisconnected(context)
                }
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                notifyBtConnected(context)
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                notifyBtDisconnected(context)
            }
        }
    }

    private fun notifyBtConnected(context: Context) {
        val serviceIntent = Intent(context, MusicService::class.java).apply {
            this.action = MusicService.ACTION_BT_CONNECTED
        }
        startServiceSafely(context, serviceIntent)
    }

    private fun notifyBtDisconnected(context: Context) {
        val serviceIntent = Intent(context, MusicService::class.java).apply {
            this.action = MusicService.ACTION_PAUSE
        }
        startServiceSafely(context, serviceIntent)
    }

    private fun startServiceSafely(context: Context, serviceIntent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Exception) {
        }
    }
}
