package com.checkpointvpn.oneclick

import android.app.Activity
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.checkpointvpn.oneclick.vpn.CheckpointVpnService

class VpnConsentActivity : ComponentActivity() {
    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            CheckpointVpnService.start(this)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prepare = VpnService.prepare(this)
        if (prepare == null) {
            CheckpointVpnService.start(this)
            finish()
        } else {
            vpnConsentLauncher.launch(prepare)
        }
    }
}
