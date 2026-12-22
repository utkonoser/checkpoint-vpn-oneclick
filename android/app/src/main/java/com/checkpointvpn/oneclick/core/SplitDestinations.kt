package com.checkpointvpn.oneclick.core

import java.net.Inet4Address
import java.net.InetAddress

object SplitDestinations {
    data class Parsed(
        val cidrs: List<String>,
        val hosts: List<String>,
    ) {
        val isEmpty: Boolean get() = cidrs.isEmpty() && hosts.isEmpty()
    }

    fun parse(raw: String): Parsed {
        val cidrs = mutableListOf<String>()
        val hosts = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            var entry = trimmed
            if (entry.startsWith("*.")) {
                entry = entry.substring(2)
            } else if (entry.startsWith(".")) {
                entry = entry.substring(1)
            }
            if (entry.isEmpty()) continue
            val key = entry.lowercase()
            if (!seen.add(key)) continue

            if (looksLikeCidrOrIpv4(entry)) {
                cidrs.add(normalizeIpv4OrCidr(entry))
            } else {
                hosts.add(key)
            }
        }
        return Parsed(cidrs = cidrs, hosts = hosts)
    }

    fun resolveAddRoutes(
        raw: String,
        resolver: (String) -> List<String> = ::resolveIpv4,
    ): List<String> {
        val parsed = parse(raw)
        val routes = parsed.cidrs.toMutableList()
        val seen = routes.toMutableSet()
        for (host in parsed.hosts) {
            val ips = resolver(host)
            if (ips.isEmpty()) throw IllegalStateException("No IPv4 addresses for $host")
            for (ip in ips) {
                val cidr = "$ip/32"
                if (seen.add(cidr)) routes.add(cidr)
            }
        }
        return routes
    }

    fun resolveIgnoreRoutes(
        raw: String,
        resolver: (String) -> List<String> = ::resolveIpv4,
    ): List<String> {
        val parsed = parse(raw)
        val routes = parsed.cidrs.toMutableList()
        val seen = routes.toMutableSet()
        for (host in parsed.hosts) {
            val ips = runCatching { resolver(host) }.getOrDefault(emptyList())
            for (ip in ips) {
                val cidr = "$ip/32"
                if (seen.add(cidr)) routes.add(cidr)
            }
        }
        return routes
    }

    fun looksLikeCidrOrIpv4(value: String): Boolean {
        val parts = value.split("/", limit = 2)
        if (parts.size == 2) {
            val prefix = parts[1].toIntOrNull() ?: return false
            if (prefix !in 0..32) return false
        }
        val octets = parts[0].split(".")
        if (octets.size != 4) return false
        return octets.all { seg ->
            val n = seg.toIntOrNull() ?: return false
            n in 0..255 && seg == n.toString()
        }
    }

    private fun normalizeIpv4OrCidr(value: String): String =
        if (value.contains("/")) value else "$value/32"

    fun resolveIpv4(host: String): List<String> =
        InetAddress.getAllByName(host)
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .distinct()
}
