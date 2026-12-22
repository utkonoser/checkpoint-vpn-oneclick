package com.checkpointvpn.oneclick.core

import android.content.Context

data class VpnConfig(
    val site: String = "",
    val username: String = "",
    val loginType: String = DEFAULT_LOGIN_TYPE,
    val ignoreServerCert: Boolean = true,
    val splitDestinations: String = "",
    val excludeDestinations: String = "",
    val knownSites: List<String> = emptyList(),
) {
    val siteChoices: List<String>
        get() {
            val out = knownSites.map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            val cur = site.trim()
            if (cur.isNotEmpty() && cur !in out) out.add(0, cur)
            return out
        }

    companion object {
        const val DEFAULT_LOGIN_TYPE = "vpn_VPN_RA"
    }
}

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): VpnConfig = VpnConfig(
        site = prefs.getString(KEY_SITE, "").orEmpty(),
        username = prefs.getString(KEY_USERNAME, "").orEmpty(),
        loginType = prefs.getString(KEY_LOGIN_TYPE, VpnConfig.DEFAULT_LOGIN_TYPE)
            .orEmpty()
            .ifBlank { VpnConfig.DEFAULT_LOGIN_TYPE },
        ignoreServerCert = prefs.getBoolean(KEY_IGNORE_CERT, true),
        splitDestinations = prefs.getString(KEY_SPLIT, "").orEmpty(),
        excludeDestinations = prefs.getString(KEY_EXCLUDE, "").orEmpty(),
        knownSites = prefs.getString(KEY_KNOWN_SITES, "")
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList(),
    )

    fun save(config: VpnConfig) {
        val site = config.site.trim()
        val known = config.knownSites.map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (site.isNotEmpty()) {
            known.remove(site)
            known.add(0, site)
        }
        prefs.edit()
            .putString(KEY_SITE, site)
            .putString(KEY_USERNAME, config.username.trim())
            .putString(KEY_LOGIN_TYPE, config.loginType.trim().ifBlank { VpnConfig.DEFAULT_LOGIN_TYPE })
            .putBoolean(KEY_IGNORE_CERT, config.ignoreServerCert)
            .putString(KEY_SPLIT, config.splitDestinations)
            .putString(KEY_EXCLUDE, config.excludeDestinations)
            .putString(KEY_KNOWN_SITES, known.joinToString("\n"))
            .apply()
    }

    fun forgetSite(site: String): VpnConfig {
        val cur = load()
        val target = site.trim()
        val updatedSites = cur.knownSites.filterNot { it == target }
        val nextSite = if (cur.site.trim() == target) updatedSites.firstOrNull().orEmpty() else cur.site
        val updated = cur.copy(site = nextSite, knownSites = updatedSites)
        save(updated)
        return updated
    }

    companion object {
        private const val PREFS_NAME = "checkpoint_vpn_prefs"
        private const val KEY_SITE = "site"
        private const val KEY_USERNAME = "username"
        private const val KEY_LOGIN_TYPE = "login_type"
        private const val KEY_IGNORE_CERT = "ignore_server_cert"
        private const val KEY_SPLIT = "split_destinations"
        private const val KEY_EXCLUDE = "exclude_destinations"
        private const val KEY_KNOWN_SITES = "known_sites"
    }
}
