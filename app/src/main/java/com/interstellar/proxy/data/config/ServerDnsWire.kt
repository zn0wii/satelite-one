package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.DnsServerSpec
import com.interstellar.proxy.data.model.DnsTransport
import com.interstellar.proxy.data.model.ProxyNode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

/**
 * Core-specific shapes of subscription-declared proxy-server resolvers
 * (see [com.interstellar.proxy.data.model.ServerDns]).
 *
 * The three generators are otherwise independent; this is the one place they
 * share, because all three need the same translation of one resolver URL into
 * their core's DNS server shape.
 */
internal object ServerDnsWire {
    /**
     * Tag prefix of the sing-box DNS servers generated for node-server
     * resolvers. Distinct from every other DNS tag (`dns-local` / `dns-cn` /
     * `dns-remote` / `dns-hosts`).
     */
    private const val SINGBOX_TAG_PREFIX = "dns-node-"

    /**
     * Tag of the DNS server a hostname-addressed resolver bootstraps through.
     * An IP-literal domestic server: it needs no bootstrap of its own and
     * dials straight out — the config has no `route.default_domain_resolver`
     * to point at.
     */
    const val BOOTSTRAP_TAG = "dns-cn"

    /** Tag the Xray entries of node-server resolvers carry; their own traffic egresses direct. */
    const val XRAY_DIRECT_DNS_TAG = "direct-dns"

    /** Stable sing-box DNS server tag for one resolver — nodes sharing a resolver share the server definition. */
    fun singboxResolverTag(spec: DnsServerSpec): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(spec.key().toByteArray(Charsets.UTF_8))
        return SINGBOX_TAG_PREFIX + digest.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Canonical form of a node server hostname for DNS keys — trimmed, without the root dot, lowercased. */
    fun serverHostname(server: String): String = server.trim().trimEnd('.').lowercase()

    /**
     * sing-box DNS server object for one resolver.
     *
     * No `detour` is emitted: an absent detour is already a direct dial, and
     * sing-box refuses an explicit one at start ("detour to an empty direct
     * outbound makes no sense"). A hostname server needs a bootstrap as its
     * own `domain_resolver`: since 1.14 a domain-addressed DNS server is
     * rejected at start unless exactly one DNS server exists ("missing domain
     * resolver for domain server address").
     */
    fun singboxServer(spec: DnsServerSpec, tag: String): JsonObject = buildJsonObject {
        put("type", spec.transport.wire)
        put("tag", tag)
        put("server", spec.host)
        // defaults are left to the core rather than spelled out
        spec.port?.let { put("server_port", it) }
        spec.path?.let { put("path", it) }
        if (!spec.hostIsIp) put("domain_resolver", BOOTSTRAP_TAG)
    }

    /** What the sing-box generator needs: one DNS server per referenced resolver, and the pinned servers. */
    class Singbox(
        /** Outbound tag → the DNS server its outbound resolves its server address through. */
        val resolverByTag: Map<String, String>,
        /** DNS server objects for every referenced resolver, first-reference order. */
        val servers: List<JsonObject>,
        /** Server hostname → pinned address; the first node to name a server decides it. */
        val pinned: Map<String, String>,
    )

    /**
     * sing-box has no equivalent of mihomo's proxy-server-nameserver, so a
     * hinted outbound carries `domain_resolver` → a dedicated DNS server
     * (the single [com.interstellar.proxy.data.model.ServerDns.preferredSpec];
     * a pinned address joins the hosts layer instead and needs no resolver).
     */
    fun singbox(nodes: List<ProxyNode>, tags: List<String>): Singbox {
        val resolverByTag = linkedMapOf<String, String>()
        val specsByTag = linkedMapOf<String, DnsServerSpec>()
        val pinned = linkedMapOf<String, String>()
        for ((node, tag) in nodes.zip(tags)) {
            val hint = node.serverDnsHint() ?: continue
            val server = serverHostname(node.server)
            val address = hint.host
            if (address != null) {
                pinned.putIfAbsent(server, address)
                continue
            }
            val spec = hint.preferredSpec() ?: continue
            val resolverTag = singboxResolverTag(spec)
            resolverByTag[tag] = resolverTag
            specsByTag.putIfAbsent(resolverTag, spec)
        }
        val servers = specsByTag.map { (tag, spec) -> singboxServer(spec, tag) }
        return Singbox(resolverByTag, servers, pinned)
    }

    /** mihomo nameserver URL: always an explicit scheme, never the `#proxy` adapter suffix (it names an adapter of the subscription's own config, which the generated one doesn't define — mihomo refuses to load over an unknown one). */
    fun mihomoResolverUrl(spec: DnsServerSpec): String = spec.url

    /** What the mihomo generator needs: `proxy-server-nameserver-policy` rows and top-level `hosts` rows. */
    class Mihomo(
        /** Server hostname → its resolver list in subscription order. */
        val policy: Map<String, List<String>>,
        val hosts: Map<String, String>,
    )

    /** mihomo has the native slot for them: `dns.proxy-server-nameserver-policy`; every other hostname keeps the app's list. */
    fun mihomo(nodes: List<ProxyNode>): Mihomo {
        val policy = linkedMapOf<String, List<String>>()
        val hosts = linkedMapOf<String, String>()
        for (node in nodes) {
            val hint = node.serverDnsHint() ?: continue
            val server = serverHostname(node.server)
            val address = hint.host
            if (address != null) {
                hosts.putIfAbsent(server, address)
                continue
            }
            val resolvers = hint.specs().map(::mihomoResolverUrl)
            if (resolvers.isNotEmpty()) policy.putIfAbsent(server, resolvers)
        }
        return Mihomo(policy, hosts)
    }

    /**
     * Xray `dns.servers` entry address for one resolver (`address`, plus
     * `port` where the address form has no place for it). A bare address is
     * UDP in Xray; its port goes in the `port` field.
     */
    fun xrayResolverAddress(spec: DnsServerSpec): JSONObject {
        val server = JSONObject().put("address", if (spec.transport == DnsTransport.UDP) spec.host else spec.url)
        if (spec.transport == DnsTransport.UDP) spec.port?.let { server.put("port", it) }
        return server
    }

    /** What the Xray generator needs: DNS server entries carrying the node-server resolvers, and `dns.hosts` rows. */
    class Xray(
        val servers: List<JSONObject>,
        val hosts: Map<String, String>,
    )

    /**
     * Each resolver becomes one server entry carrying every server hostname
     * it resolves in `domains`. Xray answers a name from the entries whose
     * list matches it, tried in order — so entries are emitted rank by rank
     * (every node's first-choice resolver before any second choice, see
     * [com.interstellar.proxy.data.model.ServerDns.rankedSpecs]).
     * `skipFallback` keeps them off every other query and the direct tag
     * sends their own traffic direct: resolving a node's server bootstraps
     * that node.
     */
    fun xray(nodes: List<ProxyNode>): Xray {
        val hosts = linkedMapOf<String, String>()
        // A pinned address settles the server; its resolver list is unused.
        val resolvers = mutableListOf<Pair<String, List<DnsServerSpec>>>()
        for (node in nodes) {
            val hint = node.serverDnsHint() ?: continue
            val server = serverHostname(node.server)
            val address = hint.host
            if (address != null) {
                hosts.putIfAbsent(server, address)
            } else {
                resolvers.add(server to hint.rankedSpecs())
            }
        }
        // address entry → server hostnames, in emission order
        val entries = mutableListOf<Pair<JSONObject, MutableList<String>>>()
        val ranks = resolvers.maxOfOrNull { it.second.size } ?: 0
        for (rank in 0 until ranks) {
            for ((server, specs) in resolvers) {
                val address = xrayResolverAddress(specs[rank])
                val entry = entries.firstOrNull { sameResolver(it.first, address) }
                if (entry != null) {
                    if (server !in entry.second) entry.second.add(server)
                } else {
                    entries.add(address to mutableListOf(server))
                }
            }
        }
        val servers = entries.map { (address, domains) ->
            JSONObject(address.toString())
                .put("domains", JSONArray(domains))
                .put("skipFallback", true)
                .put("tag", XRAY_DIRECT_DNS_TAG)
        }
        return Xray(servers, hosts)
    }

    /** Whether two [xrayResolverAddress] entries name the same resolver (field-wise: Android's org.json has no structural compare). */
    private fun sameResolver(a: JSONObject, b: JSONObject): Boolean =
        a.optString("address") == b.optString("address") && a.optInt("port", -1) == b.optInt("port", -1)
}
