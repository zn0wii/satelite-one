package com.interstellar.proxy.data.subscription

import com.interstellar.proxy.data.model.ProxyNode
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.isIpLiteral
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Proxy-server resolvers a Clash document declares outside `proxies:` — the
 * parts that decide how node server hostnames resolve:
 *
 * - `dns.proxy-server-nameserver`: resolvers for every proxy server;
 * - `dns.proxy-server-nameserver-policy`: per-domain overrides;
 * - top-level `hosts`: static addresses.
 *
 * Airports that hand out private node hostnames (public DNS answers
 * NXDOMAIN) rely on these, and Clash clients that keep the document's DNS
 * section resolve them natively. Nodes carry the result as
 * [ProxyNode.serverDns] so each generator can wire it into its core.
 */
class ServerDnsDoc private constructor(
    private val nameservers: List<String>,
    /** Pattern (as written, possibly several comma-separated) → resolvers, in document order. */
    private val policy: List<Pair<String, List<String>>>,
    /** Lowercased domain key → address, in document order. */
    private val hosts: List<Pair<String, String>>,
) {
    /**
     * Resolvers declared for [server]: those of its most specific policy
     * entry, else the document-wide list.
     */
    fun nameserversFor(server: String): List<String> {
        var bestScore = 0
        var best: List<String>? = null
        for ((key, servers) in policy) {
            // A key may list several patterns, comma-separated.
            val score = key.split(',').mapNotNull { domainKeySpecificity(it, server) }.maxOrNull() ?: continue
            if (best == null || score > bestScore) {
                bestScore = score
                best = servers
            }
        }
        return best ?: nameservers
    }

    /** Static address declared for [server], most specific row first. */
    fun hostFor(server: String): String? {
        var bestScore = 0
        var best: String? = null
        for ((domain, address) in hosts) {
            val score = domainKeySpecificity(domain, server) ?: continue
            if (best == null || score > bestScore) {
                bestScore = score
                best = address
            }
        }
        return best
    }

    /** What the document declares for one node server; null when nothing usable. */
    fun hintFor(server: String): ServerDns? = ServerDns.of(nameserversFor(server), hostFor(server))

    /**
     * Fold the declarations into nodes: every node whose server is a hostname
     * takes the resolvers (and static address, if any) declared for it.
     * IP-literal servers have nothing to resolve and stay bare. Nodes without
     * a hint keep their identity.
     */
    fun apply(nodes: List<ProxyNode>): List<ProxyNode> = nodes.map { node ->
        val server = normalizeHostname(node.server)
        if (server.isEmpty() || isIpLiteral(node.server)) {
            node
        } else {
            hintFor(server)?.let { hint -> node.copy(serverDns = hint) } ?: node
        }
    }

    companion object {
        /**
         * Read the declarations of a Clash document ([content]); null when it
         * declares nothing. Rows that aren't usable resolvers are ignored
         * here — whether a resolver URL is usable is decided by
         * [ServerDns.of] once the applicable list is known.
         */
        fun extract(content: String): ServerDnsDoc? = YamlToJson.convert(content)?.let(::extract)

        fun extract(root: JsonElement): ServerDnsDoc? {
            val document = root as? JsonObject ?: return null
            val nameservers = mutableListOf<String>()
            val policy = mutableListOf<Pair<String, List<String>>>()
            val hosts = mutableListOf<Pair<String, String>>()
            document.obj("dns")?.let { dns ->
                dns.strList("proxy-server-nameserver")?.let(nameservers::addAll)
                dns.obj("proxy-server-nameserver-policy")?.forEach { (pattern, value) ->
                    value.strings().takeIf { it.isNotEmpty() }?.let { policy.add(pattern to it) }
                }
            }
            // Rows carrying an address can be pinned to a node's server.
            document.obj("hosts")?.forEach { (key, value) ->
                val domain = normalizeHostname(key)
                val address = value.strings().map { it.trim() }.firstOrNull(::isIpLiteral)
                if (domain.isNotEmpty() && address != null && hosts.none { it.first == domain }) {
                    hosts.add(domain to address)
                }
            }
            if (nameservers.isEmpty() && policy.isEmpty() && hosts.isEmpty()) return null
            return ServerDnsDoc(nameservers, policy, hosts)
        }
    }
}

/** A list value as written: a YAML list, or a single (comma-separated) scalar. */
private fun JsonElement.strings(): List<String> = when {
    this is JsonArray -> mapNotNull { el ->
        (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
    }
    this is JsonPrimitive && this !is JsonNull -> content.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    else -> emptyList()
}

internal fun normalizeHostname(host: String): String = host.trim().trimEnd('.').lowercase()

/**
 * How specifically a Clash domain key (a `proxy-server-nameserver-policy`
 * entry, a `hosts` row) covers [server]; higher wins, null = no match.
 * Follows mihomo's domain trie: `example.com` is exact, a leading `+.`
 * adds the subdomains, a bare leading dot covers subdomains only, and a `*`
 * label stands for exactly one label. More literal labels outrank wilder
 * keys, and of two keys with the same labels the wildcard outranks the dot
 * wildcard. Keys that can't be evaluated against a single hostname
 * (`geosite:` / `rule-set:` references, misplaced wildcards) never match —
 * the node then takes the document-wide resolver list.
 */
internal fun domainKeySpecificity(rawKey: String, rawServer: String): Int? {
    var key = normalizeHostname(rawKey)
    val server = normalizeHostname(rawServer)
    var plus = false
    var dot = false
    if (key.startsWith("+.")) {
        key = key.substring(2)
        plus = true
    }
    if (key.startsWith(".")) {
        key = key.substring(1)
        dot = true
    }
    val labels = key.split('.')
    if (labels.any { it.isEmpty() || (it != "*" && it.any { c -> c in "*+:" }) }) return null
    val serverLabels = server.split('.')
    if (serverLabels.any { it.isEmpty() }) return null
    val coversTail = labels.asReversed().zip(serverLabels.asReversed()).all { (k, label) -> k == "*" || k == label }
    if (!coversTail) return null
    val sameDepth = labels.size == serverLabels.size
    // The bare and `*.` forms cover the hostname itself only, the bare dot
    // covers subdomains only.
    val covers = when {
        sameDepth && !dot -> true
        sameDepth -> plus
        else -> plus || dot
    }
    if (!covers) return null
    val literals = labels.count { it != "*" }
    return ((literals * 8 + if (sameDepth) 4 else 0) - (labels.size - literals)).coerceAtLeast(0)
}
