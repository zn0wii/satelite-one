package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.DnsOverrideEntry
import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.parseDnsServerUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Test

/**
 * sing-box config invariants that the core rejects outright at start —
 * kept here so a builder change can't reintroduce a fatal startup error.
 */
class ConfigBuilderTest {

    private val nodes = listOf(
        ProxyNode(
            id = "1", name = "🇭🇰 香港 01", type = NodeType.VMESS,
            server = "hk1.example.com", port = 443, uuid = "uuid-1",
            tls = true, sni = "hk1.example.com",
        ),
    )

    private fun dnsServers(mode: ConfigBuilder.OutboundMode): List<JsonObject> {
        val json = Json.parseToJsonElement(
            // adBlock/bypassCn off: their rule-sets hit RulesStore, which needs
            // the Android Application context and is irrelevant to DNS shape
            ConfigBuilder.build(
                nodes,
                ConfigBuilder.BuildOptions(mode = mode, adBlock = false, bypassCn = false),
            ),
        ).jsonObject
        return json["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
    }

    @Test
    fun `direct mode omits dns detour - empty direct detour is a fatal sing-box error`() {
        val servers = dnsServers(ConfigBuilder.OutboundMode.DIRECT)
        val remote = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        check("detour" !in remote) { "dns-remote must not carry a detour in DIRECT mode" }
        val json = kotlinx.serialization.json.Json.parseToJsonElement(
            ConfigBuilder.build(
                nodes,
                ConfigBuilder.BuildOptions(
                    mode = ConfigBuilder.OutboundMode.DIRECT,
                    adBlock = false,
                    bypassCn = false,
                ),
            ),
        ).jsonObject
        val dns = json["dns"]!!.jsonObject
        check(dns["final"]!!.jsonPrimitive.content == "dns-cn") {
            "DIRECT mode must not resolve via dns-remote (bare 1.1.1.1 DoH is unreachable in CN)"
        }
    }

    @Test
    fun `proxied modes detour remote dns through the selector group`() {
        val remote = dnsServers(ConfigBuilder.OutboundMode.RULE)
            .first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        check(remote["detour"]!!.jsonPrimitive.content == "手动选择") { "dns-remote detour" }
    }

    @Test
    fun `rule-mode fallback direct sends unmatched traffic to the direct outbound`() {
        val json = kotlinx.serialization.json.Json.parseToJsonElement(
            ConfigBuilder.build(
                nodes,
                ConfigBuilder.BuildOptions(
                    mode = ConfigBuilder.OutboundMode.RULE,
                    adBlock = false,
                    bypassCn = false,
                    fallbackDirect = true,
                ),
            ),
        ).jsonObject
        check(json["route"]!!.jsonObject["final"]!!.jsonPrimitive.content == "direct") {
            "fallbackDirect must set route.final to the direct outbound"
        }
    }

    @Test
    fun `default rule mode and global mode keep the proxy as fallback`() {
        for (mode in listOf(ConfigBuilder.OutboundMode.RULE, ConfigBuilder.OutboundMode.GLOBAL)) {
            val json = kotlinx.serialization.json.Json.parseToJsonElement(
                ConfigBuilder.build(
                    nodes,
                    ConfigBuilder.BuildOptions(mode = mode, adBlock = false, bypassCn = false),
                ),
            ).jsonObject
            check(json["route"]!!.jsonObject["final"]!!.jsonPrimitive.content == "手动选择") {
                "$mode must keep the proxy group as route.final"
            }
        }
    }

    // ---- subscription-declared node-server resolvers, and the probe lane ----

    private val resolver = parseDnsServerUrl("tcp://192.0.2.10:39321")!!

    private fun hinted(
        server: String = "edge.node",
        resolvers: List<String> = listOf("tcp://192.0.2.10:39321"),
        host: String? = null,
    ) = ProxyNode(
        id = server, name = "🚀 $server", type = NodeType.TROJAN, server = server, port = 443,
        password = "p", tls = true, serverDns = ServerDns.of(resolvers, host)!!,
    )

    private val plain = ProxyNode(
        id = "plain", name = "plain", type = NodeType.TROJAN, server = "plain.example", port = 443,
        password = "p", tls = true,
    )

    private val noRuleSets = ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.RULE, adBlock = false, bypassCn = false)

    private fun buildJson(nodes: List<ProxyNode>, options: ConfigBuilder.BuildOptions): JsonObject =
        Json.parseToJsonElement(ConfigBuilder.build(nodes, options)).jsonObject

    private fun JsonObject.tag(): String = this["tag"]!!.jsonPrimitive.content

    private fun outboundsOf(json: JsonObject): Map<String, JsonObject> =
        json["outbounds"]!!.jsonArray.associate { it.jsonObject.tag() to it.jsonObject }

    private fun dnsServersOf(json: JsonObject): List<JsonObject> =
        json["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun `a hinted node resolves its server through a dedicated dns server`() {
        val json = buildJson(listOf(hinted(), plain), noRuleSets)
        val resolverTag = ServerDnsWire.singboxResolverTag(resolver)
        val server = dnsServersOf(json).first { it.tag() == resolverTag }
        check(server["type"]!!.jsonPrimitive.content == "tcp" && server["server"]!!.jsonPrimitive.content == "192.0.2.10")
        // a resolver dials straight out: no detour (sing-box rejects an explicit direct one)
        check("detour" !in server)
        val outbounds = outboundsOf(json)
        check(outbounds["🚀 edge.node"]!!["domain_resolver"]!!.jsonPrimitive.content == resolverTag)
        // every other node resolves through the app's own DNS settings, as before
        check("domain_resolver" !in outbounds["plain"]!!)
    }

    @Test
    fun `nodes sharing a resolver share one dns server definition`() {
        val json = buildJson(listOf(hinted(), hinted("other.node"), hinted("third.node", listOf("tls://192.0.2.10:853"))), noRuleSets)
        val nodeResolvers = dnsServersOf(json).filter { it.tag().startsWith("dns-node-") }
        check(nodeResolvers.map { it["type"]!!.jsonPrimitive.content to it["server_port"]!!.jsonPrimitive.int } == listOf("tcp" to 39321, "tls" to 853)) {
            "$nodeResolvers"
        }
        val outbounds = outboundsOf(json)
        check(outbounds["🚀 edge.node"]!!["domain_resolver"] == outbounds["🚀 other.node"]!!["domain_resolver"])
        check(outbounds["🚀 third.node"]!!["domain_resolver"]!!.jsonPrimitive.content == nodeResolvers[1].tag())
    }

    @Test
    fun `a shadow-tls detour resolves the server the same way as its node`() {
        // the detour dials the same server address, so it needs the same resolver
        val node = ProxyNode(
            id = "st", name = "st", type = NodeType.VMESS, server = "edge.node", port = 443, uuid = "u",
            shadowTls = ProxyNode.ShadowTlsParams(version = 3, password = "x", sni = "cover.example"),
            serverDns = ServerDns.of(listOf("tcp://192.0.2.10:39321"), null),
        )
        val outbounds = outboundsOf(buildJson(listOf(node), noRuleSets))
        check(outbounds["st"]!!["detour"]!!.jsonPrimitive.content == "st-shadowtls")
        for (tag in listOf("st", "st-shadowtls")) {
            check(outbounds[tag]!!["domain_resolver"]!!.jsonPrimitive.content == ServerDnsWire.singboxResolverTag(resolver)) { tag }
        }
    }

    @Test
    fun `a pinned server address joins the hosts layer instead of a resolver`() {
        val json = buildJson(listOf(hinted(host = "192.0.2.11"), plain), noRuleSets)
        // resolvers were declared for it too — a pinned address settles the name
        check("domain_resolver" !in outboundsOf(json)["🚀 edge.node"]!!)
        val servers = dnsServersOf(json)
        check(servers.none { it.tag().startsWith("dns-node-") })
        val hosts = servers.first { it.tag() == "dns-hosts" }
        check(hosts["type"]!!.jsonPrimitive.content == "hosts")
        check(hosts["predefined"]!!.jsonObject == buildJsonObject { put("edge.node", "192.0.2.11") })
        // and it answers for that name ahead of every other DNS rule
        check(json["dns"]!!.jsonObject["rules"]!!.jsonArray.first().jsonObject == buildJsonObject {
            putJsonArray("domain") { add("edge.node") }
            put("server", "dns-hosts")
        })
    }

    @Test
    fun `the user's own rows win in the hosts layer`() {
        val options = noRuleSets.copy(
            dnsOverrides = listOf(DnsOverrideEntry(id = "u", domains = "edge.node, Mine.Example.", ip = "10.9.9.9")),
        )
        val json = buildJson(listOf(hinted(host = "192.0.2.11"), hinted("pinned.node", host = "2001:db8::2")), options)
        val predefined = dnsServersOf(json).first { it.tag() == "dns-hosts" }["predefined"]!!.jsonObject
        check(
            predefined == buildJsonObject {
                put("edge.node", "10.9.9.9")
                put("mine.example", "10.9.9.9")
                put("pinned.node", "2001:db8::2")
            },
        ) { "$predefined" }
        val rule = json["dns"]!!.jsonObject["rules"]!!.jsonArray.first().jsonObject
        check(rule["domain"]!!.jsonArray.map { it.jsonPrimitive.content } == predefined.keys.toList())
    }

    @Test
    fun `a resolver named by a hostname bootstraps through the domestic dns`() {
        val json = buildJson(listOf(hinted(resolvers = listOf("https://pb-dns.example.com:8443/dns-query/t0ken"))), noRuleSets)
        val server = dnsServersOf(json).first { it.tag().startsWith("dns-node-") }
        check(
            server == buildJsonObject {
                put("type", "https")
                put("tag", ServerDnsWire.singboxResolverTag(parseDnsServerUrl("https://pb-dns.example.com:8443/dns-query/t0ken")!!))
                put("server", "pb-dns.example.com")
                put("server_port", 8443)
                put("path", "/dns-query/t0ken")
                put("domain_resolver", "dns-cn")
            },
        ) { "$server" }
        // the bootstrap is an IP-literal server: it needs no resolver of its own
        val dnsCn = dnsServersOf(json).first { it.tag() == "dns-cn" }
        check(dnsCn["type"]!!.jsonPrimitive.content == "udp" && "domain_resolver" !in dnsCn)
    }

    @Test
    fun `nodes without a declared resolver leave dns as it was`() {
        // an IP-literal server has nothing to resolve, hint or not
        val json = buildJson(listOf(plain, hinted("192.0.2.11")), noRuleSets)
        check(dnsServersOf(json).none { it.tag().startsWith("dns-node-") || it.tag() == "dns-hosts" })
        check(outboundsOf(json).values.none { "domain_resolver" in it })
        check(json["dns"]!!.jsonObject["rules"]!!.jsonArray.first().jsonObject["outbound"]!!.jsonPrimitive.content == "any")
    }

    @Test
    fun `the probe lane carries one account per node and routes each out through its node`() {
        val lane = ProbeLane(port = 26487, secret = "s3cret")
        val json = buildJson(listOf(hinted(), plain), noRuleSets.copy(probe = lane))

        val probeIn = json["inbounds"]!!.jsonArray.map { it.jsonObject }.first { it.tag() == ProbeLane.INBOUND_TAG }
        // loopback-only, password-protected; the outbound tag is the username (UTF-8 tags included)
        check(probeIn["type"]!!.jsonPrimitive.content == "mixed")
        check(probeIn["listen"]!!.jsonPrimitive.content == "127.0.0.1" && probeIn["listen_port"]!!.jsonPrimitive.int == 26487)
        check(
            probeIn["users"]!!.jsonArray.map { it.jsonObject.let { u -> u["username"]!!.jsonPrimitive.content to u["password"]!!.jsonPrimitive.content } } ==
                listOf("🚀 edge.node" to "s3cret", "plain" to "s3cret"),
        )

        val rules = json["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        fun laneRule(tag: String) = buildJsonObject {
            putJsonArray("inbound") { add(ProbeLane.INBOUND_TAG) }
            putJsonArray("auth_user") { add(tag) }
            put("outbound", tag)
        }
        // one rule per account, right behind sniff: ahead of every user rule,
        // whatever the mode and route.final say
        check(rules[0] == buildJsonObject { put("action", "sniff") })
        check(rules[1] == laneRule("🚀 edge.node"))
        check(rules[2] == laneRule("plain"))
        check(rules[3] == buildJsonObject { put("protocol", "dns"); put("action", "hijack-dns") })
        check(rules.drop(4).none { "auth_user" in it })
        // the lane is no outbound, and nothing else moved
        check(ProbeLane.INBOUND_TAG !in outboundsOf(json))
        check(json["route"]!!.jsonObject["final"]!!.jsonPrimitive.content == ConfigBuilder.GROUP_TAG)
    }

    @Test
    fun `no lane unless asked for`() {
        val json = buildJson(listOf(hinted(), plain), noRuleSets)
        check(json["inbounds"]!!.jsonArray.map { it.jsonObject.tag() }.none { it == ProbeLane.INBOUND_TAG })
        check(json["route"]!!.jsonObject["rules"]!!.jsonArray.none { "auth_user" in it.jsonObject })
    }
}
