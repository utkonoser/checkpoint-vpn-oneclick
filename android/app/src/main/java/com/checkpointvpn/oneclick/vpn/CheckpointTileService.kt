package com.checkpointvpn.oneclick.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.checkpointvpn.oneclick.VpnConsentActivity
import com.checkpointvpn.oneclick.core.AppPrefs

class CheckpointTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val state = VpnStateHolder.state.value
        when (state.status) {
            VpnStatus.CONNECTED, VpnStatus.CONNECTING -> {
                CheckpointVpnService.stop(this)
            }
            VpnStatus.IDLE -> {
                val prepare = VpnService.prepare(this)
                if (prepare == null) {
                    CheckpointVpnService.start(this)
                } else {
                    val consentIntent = Intent(this, VpnConsentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val pi = PendingIntent.getActivity(
                            this,
                            0,
                            consentIntent,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                        startActivityAndCollapse(pi)
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityAndCollapse(consentIntent)
                    }
                }
            }
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val state = VpnStateHolder.state.value
        val site = state.server ?: AppPrefs(this).load().site.trim().ifEmpty { null }
        tile.label = "Work VPN"
        when (state.status) {
            VpnStatus.CONNECTED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = state.ipAddress ?: site ?: "Connected"
            }
            VpnStatus.CONNECTING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "Connecting…"
            }
            VpnStatus.IDLE -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = site ?: "Disconnected"
            }
        }
        tile.updateTile()
    }
}
