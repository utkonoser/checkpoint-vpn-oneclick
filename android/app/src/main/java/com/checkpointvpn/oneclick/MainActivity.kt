package com.checkpointvpn.oneclick

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.checkpointvpn.oneclick.core.AppPrefs
import com.checkpointvpn.oneclick.core.QrImporter
import com.checkpointvpn.oneclick.core.SecretStore
import com.checkpointvpn.oneclick.core.Totp
import com.checkpointvpn.oneclick.core.VpnConfig
import com.checkpointvpn.oneclick.vpn.CheckpointVpnService
import com.checkpointvpn.oneclick.vpn.NativeBridge
import com.checkpointvpn.oneclick.vpn.VpnStateHolder
import com.checkpointvpn.oneclick.vpn.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NativeBridge.ensureLoaded(filesDir.absolutePath)

        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = scheme) {
                CheckpointAppScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CheckpointAppScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { AppPrefs(context) }
    val secrets = remember { SecretStore(context) }

    val vpnState by VpnStateHolder.state.collectAsState()

    var config by remember { mutableStateOf(prefs.load()) }
    var passwordInput by remember { mutableStateOf("") }
    var totpInput by remember { mutableStateOf("") }
    var hasPassword by remember(config.site) { mutableStateOf(config.site.isNotBlank() && secrets.hasPassword(config.site)) }
    var hasTotp by remember(config.site) { mutableStateOf(config.site.isNotBlank() && secrets.hasTotpSecret(config.site)) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var discovering by remember { mutableStateOf(false) }
    var discoveredLoginTypes by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(500L)
        }
    }

    val liveTotpSecret = remember(config.site, hasTotp) {
        val raw = config.site.trim().takeIf { it.isNotEmpty() }?.let { secrets.getTotpSecret(it) }
        raw?.let { runCatching { Totp.parseSecret(it) }.getOrNull() }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    val vpnConsentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            CheckpointVpnService.start(context)
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { QrImporter.decodeFromImageUri(context, uri) }
                .onSuccess { normalized ->
                    val site = config.site.trim()
                    if (site.isNotEmpty()) {
                        prefs.save(config)
                        secrets.setTotpSecret(site, normalized)
                        hasTotp = true
                        totpInput = ""
                        feedback = "TOTP imported from QR image."
                    } else {
                        totpInput = normalized
                        feedback = "QR decoded — enter gateway and tap Save credentials."
                    }
                }
                .onFailure { err ->
                    feedback = err.message ?: "Failed to decode QR image."
                }
        }
    }

    fun saveConfig(updated: VpnConfig) {
        config = updated
        prefs.save(updated)
    }

    fun startConnect() {
        prefs.save(config)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val prepare = VpnService.prepare(context)
        if (prepare == null) {
            CheckpointVpnService.start(context)
        } else {
            vpnConsentLauncher.launch(prepare)
        }
    }

    val canConnect = vpnState.status == VpnStatus.IDLE &&
        config.site.isNotBlank() &&
        config.username.isNotBlank() &&
        hasPassword &&
        hasTotp

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Check Point VPN") },
                navigationIcon = {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        modifier = Modifier.padding(start = 16.dp, end = 8.dp),
                        tint = when (vpnState.status) {
                            VpnStatus.CONNECTED -> MaterialTheme.colorScheme.primary
                            VpnStatus.CONNECTING -> MaterialTheme.colorScheme.tertiary
                            VpnStatus.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Primary Connect / Status card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (vpnState.status) {
                        VpnStatus.CONNECTED -> MaterialTheme.colorScheme.primaryContainer
                        VpnStatus.CONNECTING -> MaterialTheme.colorScheme.tertiaryContainer
                        VpnStatus.IDLE -> MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = when (vpnState.status) {
                            VpnStatus.CONNECTED -> "Connected"
                            VpnStatus.CONNECTING -> "Connecting…"
                            VpnStatus.IDLE -> "Disconnected"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    val subtitle = when (vpnState.status) {
                        VpnStatus.CONNECTED -> listOfNotNull(
                            vpnState.server ?: config.site.takeIf { it.isNotBlank() },
                            vpnState.ipAddress
                        ).joinToString(" · ")
                        VpnStatus.CONNECTING -> vpnState.server ?: config.site
                        VpnStatus.IDLE -> config.site.ifBlank { "Set up a gateway below" }
                    }
                    Text(text = subtitle, style = MaterialTheme.typography.bodyMedium)

                    if (vpnState.status == VpnStatus.IDLE) {
                        Button(
                            onClick = { startConnect() },
                            enabled = canConnect,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Text("Connect")
                        }
                    } else {
                        Button(
                            onClick = { CheckpointVpnService.stop(context) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Text(if (vpnState.status == VpnStatus.CONNECTING) "Cancel" else "Disconnect")
                        }
                    }
                }
            }

            // Error banner
            vpnState.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

            // Live TOTP card
            if (liveTotpSecret != null) {
                val code = Totp.code(liveTotpSecret, nowMs)
                val remMs = Totp.millisRemaining(liveTotpSecret.period, nowMs)
                val progress = (remMs.toFloat() / (liveTotpSecret.period * 1000f)).coerceIn(0f, 1f)
                val formatted = if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("TOTP", code))
                            Toast.makeText(context, "TOTP copied", Toast.LENGTH_SHORT).show()
                        }
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("Live TOTP", style = MaterialTheme.typography.labelMedium)
                                Text(
                                    text = formatted,
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${(remMs / 1000L) + 1}s", style = MaterialTheme.typography.labelLarge)
                                IconButton(onClick = {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("TOTP", code))
                                    Toast.makeText(context, "TOTP copied", Toast.LENGTH_SHORT).show()
                                }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy TOTP")
                                }
                            }
                        }
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Saved gateways switcher
            if (config.siteChoices.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Saved gateways", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        config.siteChoices.forEach { site ->
                            FilterChip(
                                selected = site == config.site.trim(),
                                onClick = {
                                    saveConfig(config.copy(site = site))
                                    hasPassword = secrets.hasPassword(site)
                                    hasTotp = secrets.hasTotpSecret(site)
                                },
                                label = { Text(site) },
                                trailingIcon = if (config.siteChoices.size > 1) {
                                    {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Forget $site",
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clickable {
                                                    secrets.clearSite(site)
                                                    config = prefs.forgetSite(site)
                                                    hasPassword = config.site.isNotBlank() && secrets.hasPassword(config.site)
                                                    hasTotp = config.site.isNotBlank() && secrets.hasTotpSecret(config.site)
                                                }
                                        )
                                    }
                                } else null
                            )
                        }
                    }
                }
            }

            // Gateway & Login Settings
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Gateway Settings", style = MaterialTheme.typography.titleMedium)

                    OutlinedTextField(
                        value = config.site,
                        onValueChange = {
                            val updated = config.copy(site = it)
                            config = updated
                            val trimmed = it.trim()
                            hasPassword = trimmed.isNotEmpty() && secrets.hasPassword(trimmed)
                            hasTotp = trimmed.isNotEmpty() && secrets.hasTotpSecret(trimmed)
                        },
                        label = { Text("Gateway hostname") },
                        placeholder = { Text("vpn.example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = config.username,
                        onValueChange = { saveConfig(config.copy(username = it)) },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = config.loginType,
                            onValueChange = { saveConfig(config.copy(loginType = it)) },
                            label = { Text("Login type") },
                            placeholder = { Text(VpnConfig.DEFAULT_LOGIN_TYPE) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(
                            onClick = {
                                val site = config.site.trim()
                                if (site.isEmpty()) {
                                    feedback = "Enter gateway hostname first."
                                    return@FilledTonalButton
                                }
                                prefs.save(config)
                                discovering = true
                                feedback = null
                                scope.launch {
                                    val json = withContext(Dispatchers.IO) {
                                        NativeBridge.nativeDiscoverLoginTypes(site, config.ignoreServerCert)
                                    }
                                    discovering = false
                                    runCatching {
                                        val obj = JSONObject(json)
                                        val err = obj.optString("error").takeIf { it.isNotBlank() && it != "null" }
                                        if (err != null) {
                                            feedback = err
                                        } else {
                                            val arr = obj.optJSONArray("loginTypes")
                                            val items = mutableListOf<Pair<String, String>>()
                                            if (arr != null) {
                                                for (i in 0 until arr.length()) {
                                                    val it = arr.getJSONObject(i)
                                                    items.add(it.getString("id") to it.optString("displayName"))
                                                }
                                            }
                                            discoveredLoginTypes = items
                                            if (items.size == 1) {
                                                saveConfig(config.copy(loginType = items[0].first))
                                            }
                                            feedback = if (items.isEmpty()) "No login types returned." else "Found ${items.size} login type(s)."
                                        }
                                    }.onFailure { feedback = it.message }
                                }
                            },
                            enabled = !discovering && config.site.isNotBlank()
                        ) {
                            if (discovering) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(4.dp))
                                Text("Discover")
                            }
                        }
                    }

                    if (discoveredLoginTypes.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            discoveredLoginTypes.forEach { (id, name) ->
                                FilterChip(
                                    selected = config.loginType == id,
                                    onClick = { saveConfig(config.copy(loginType = id)) },
                                    label = { Text(if (name.isNotBlank()) "$id ($name)" else id) }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Ignore server certificate", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Recommended for corporate Check Point gateways",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.ignoreServerCert,
                            onCheckedChange = { saveConfig(config.copy(ignoreServerCert = it)) }
                        )
                    }

                    HorizontalDivider()

                    // Credentials
                    Text("Credentials (Android Keystore)", style = MaterialTheme.typography.titleSmall)

                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text(if (hasPassword) "Password (saved — enter to replace)" else "Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = totpInput,
                        onValueChange = { totpInput = it },
                        label = { Text(if (hasTotp) "TOTP secret (saved — enter to replace)" else "TOTP secret (Base32 or otpauth://)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                runCatching { QrImporter.scanWithCamera(context) }
                                    .onSuccess { normalized ->
                                        val site = config.site.trim()
                                        if (site.isNotEmpty()) {
                                            prefs.save(config)
                                            secrets.setTotpSecret(site, normalized)
                                            hasTotp = true
                                            totpInput = ""
                                            feedback = "TOTP saved from QR scan."
                                        } else {
                                            totpInput = normalized
                                            feedback = "QR scanned — enter gateway and tap Save credentials."
                                        }
                                    }
                                    .onFailure { err ->
                                        if (err !is kotlinx.coroutines.CancellationException) {
                                            feedback = err.message ?: "QR scan failed."
                                        }
                                    }
                            }
                        }) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Scan QR")
                        }

                        OutlinedButton(onClick = {
                            imagePickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }) {
                            Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("QR Image")
                        }

                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            runCatching { Totp.normalizedSecret(clip) }
                                .onSuccess { normalized ->
                                    val site = config.site.trim()
                                    if (site.isNotEmpty()) {
                                        prefs.save(config)
                                        secrets.setTotpSecret(site, normalized)
                                        hasTotp = true
                                        totpInput = ""
                                        feedback = "TOTP pasted and saved."
                                    } else {
                                        totpInput = normalized
                                        feedback = "TOTP pasted — enter gateway and save."
                                    }
                                }
                                .onFailure { feedback = it.message ?: "Clipboard is not a TOTP secret." }
                        }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Paste TOTP")
                        }
                    }

                    Button(
                        onClick = {
                            val site = config.site.trim()
                            if (site.isEmpty()) {
                                feedback = "Enter a gateway hostname before saving."
                                return@Button
                            }
                            saveConfig(config)
                            var savedAnything = false
                            if (passwordInput.isNotEmpty()) {
                                secrets.setPassword(site, passwordInput)
                                passwordInput = ""
                                hasPassword = true
                                savedAnything = true
                            }
                            if (totpInput.isNotBlank()) {
                                val res = runCatching { Totp.normalizedSecret(totpInput) }
                                if (res.isFailure) {
                                    feedback = res.exceptionOrNull()?.message ?: "Invalid TOTP secret."
                                    return@Button
                                }
                                secrets.setTotpSecret(site, res.getOrThrow())
                                totpInput = ""
                                hasTotp = true
                                savedAnything = true
                            }
                            feedback = if (savedAnything) "Credentials saved to Android Keystore." else "Settings saved."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text("Save credentials")
                    }

                    feedback?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Split Tunnel Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Split Tunnel (default-route = false)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "One CIDR, IPv4, or hostname per line. Leave Include empty to use gateway Office Mode routes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = config.splitDestinations,
                        onValueChange = { saveConfig(config.copy(splitDestinations = it)) },
                        label = { Text("Include (only these go via VPN)") },
                        placeholder = { Text("10.0.0.0/8\n172.16.0.0/12\nintranet.example.com") },
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = config.excludeDestinations,
                        onValueChange = { saveConfig(config.copy(excludeDestinations = it)) },
                        label = { Text("Exclude from VPN") },
                        placeholder = { Text("10.1.2.3\nbypass.example.com") },
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Text(
                text = "Tip: Swipe down Quick Settings → Edit → add the \"Work VPN\" tile for 1-tap connect/disconnect without opening the app.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp)
            )
        }
    }
}
