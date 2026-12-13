package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.DnsOverrideEntry
import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.subscription.YamlToJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

/**
 * Generates a representative mihomo config and validates the emitted YAML
 * by round-tripping it through kaml (YamlToJson) — catches emitter
 * indentation/quoting bugs before they reach the core (mihomo rejects
 * malformed configs outright).
 */
class MihomoConfigBuilderTest {

    private val nodes = listOf(
        ProxyNode(
            id = "1", name = "🇭🇰 香港 01 · 测试: 节点", type = NodeType.VMESS,
            server = "hk1.example.com", port = 443, uuid = "uuid-1",
            tls = true, sni = "hk1.example.com", network = "ws", wsPath = "/path",
        ),
        ProxyNode(
            id = "2", name = "🇸🇬 SG-02", type = NodeType.HYSTERIA2,
            server = "sg2.example.net", port = 8443, password = "pw",
            hy2ObfsPassword = "obfs", upMbps = 100, downMbps = 500,
        ),
        ProxyNode(
            id = "3", name = "1.2.3.4 relay", type = NodeType.TROJAN,
            server = "1.2.3.4", port = 443, password = "tp", tls = true,
        ),
    )

    private val options = ConfigBuilder.BuildOptions(
        mode = ConfigBuilder.OutboundMode.RULE,
        selectedNodeTag = "🇸🇬 SG-02",
        includeTun = true,
    )

    @Test
    fun `emits yaml that kaml can parse with the expected structure`() {
        val yaml = MihomoConfigBuilder.build(nodes, options)
        println("=====GENERATED=====")
        println(yaml)
        println("=====END=====")
        val doc = YamlToJson.convert(yaml)?.jsonObject ?: error("generated yaml failed to parse")

        check("proxies" in doc) { "proxies missing" }
        check("proxy-groups" in doc) { "proxy-groups missing" }
        check("rules" in doc) { "rules missing" }
        check("sniffer" in doc) { "sniffer missing (domain rules depend on it)" }
        check("dns" in doc) { "dns missing" }
        val dns = doc["dns"]!!.jsonObject
        check("proxy-server-nameserver" in dns) { "node-server direct dns missing" }
        check(doc["mixed-port"]!!.jsonPrimitive.content == "2080") { "mixed-port" }
        check(doc["external-controller"]!!.jsonPrimitive.content == "127.0.0.1:19090") { "clash api" }
        check("tun" !in doc) { "tun must be absent (sidecar proxy-only + hev bridge)" }

        val proxies = doc["proxies"]!!.jsonArray
        check(proxies.size == 3) { "3 proxies, got ${proxies.size}" }
        val proxyObjs = proxies.map { it.jsonObject }
        val typeOf = { p: JsonObject -> p["type"]!!.jsonPrimitive.content }
        check(proxyObjs.any { typeOf(it) == "vmess" }) { "vmess" }
        check(proxyObjs.any { typeOf(it) == "hysteria2" }) { "hysteria2" }
        check(proxyObjs.any { typeOf(it) == "trojan" }) { "trojan" }
        check(proxyObjs.any { p -> p["name"]!!.jsonPrimitive.content == "🇭🇰 香港 01 · 测试: 节点" }) { "quoted CJK/punct name" }
        val vmess = proxyObjs.first { typeOf(it) == "vmess" }
        check("ws-opts" in vmess) { "ws opts" }
        check(vmess["servername"]!!.jsonPrimitive.content == "hk1.example.com") { "vmess sni" }
        val hy2 = proxyObjs.first { typeOf(it) == "hysteria2" }
        check(hy2["up"]!!.jsonPrimitive.content == "100 Mbps") { "hy2 up" }
        check(hy2["obfs-password"]!!.jsonPrimitive.content == "obfs") { "hy2 obfs" }

        val groups = doc["proxy-groups"]!!.jsonArray.map { it.jsonObject }
        check(groups.first()["name"]!!.jsonPrimitive.content == "手动选择") { "main select" }
        check(groups.any { it["name"]!!.jsonPrimitive.content == "auto" }) { "urltest group" }
        val mainMembers = groups.first()["proxies"]!!.jsonArray.map { it.jsonPrimitive.content }
        check(mainMembers.first() == "auto" && mainMembers.size == 4) { "selector members: $mainMembers" }

        val rules = doc["rules"]!!.jsonArray.map { it.jsonPrimitive.content }
        check(rules.last() == "MATCH,手动选择") { "final rule: ${rules.last()}" }
        check("GEOSITE,cn,DIRECT" in rules) { "cn bypass" }
        check(rules.any { it.startsWith("IP-CIDR,192.168.0.0/16,DIRECT") }) { "lan bypass" }
    }

    @Test
    fun `proxy mode strips the tun block`() {
        val yaml = MihomoConfigBuilder.build(nodes, options.copy(includeTun = false))
        check(!yaml.contains("\ntun:")) { "tun block must be absent" }
    }

    private fun rulesOf(opts: ConfigBuilder.BuildOptions): List<String> =
        YamlToJson.convert(MihomoConfigBuilder.build(nodes, opts))!!
            .jsonObject["rules"]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `overseas proxy adds geolocation-!cn before the cn bypass`() {
        val rules = rulesOf(options.copy(overseasProxy = true))
        val overseas = rules.indexOfFirst { it.startsWith("GEOSITE,geolocation-!cn,") }
        val cn = rules.indexOfFirst { it == "GEOSITE,cn,DIRECT" }
        check(overseas >= 0) { "geolocation-!cn rule missing" }
        check(cn < 0 || overseas < cn) { "overseas rule must match before the CN bypass" }
        check(rules[overseas] == "GEOSITE,geolocation-!cn,手动选择") { rules[overseas] }
    }

    @Test
    fun `fallback direct makes MATCH go DIRECT and keeps global mode proxied`() {
        val rule = rulesOf(options.copy(fallbackDirect = true))
        check(rule.last() == "MATCH,DIRECT") { "final rule: ${rule.last()}" }
        val global = rulesOf(options.copy(mode = ConfigBuilder.OutboundMode.GLOBAL, fallbackDirect = true))
        check(global.last() == "MATCH,手动选择") { "global ignores the fallback: ${global.last()}" }
    }

    // ---- subscription-declared node-server resolvers ----

    private fun hinted(
        server: String,
        resolvers: List<String> = listOf("tcp://192.0.2.10:39321"),
        host: String? = null,
    ) = ProxyNode(
        id = server, name = "🚀 $server", type = NodeType.TROJAN, server = server, port = 443,
        password = "p", tls = true, serverDns = ServerDns.of(resolvers, host)!!,
    )

    private fun docOf(opts: ConfigBuilder.BuildOptions, vararg extra: ProxyNode): JsonObject =
        YamlToJson.convert(MihomoConfigBuilder.build(nodes + extra, opts))!!.jsonObject

    @Test
    fun `delay tests report the second request of a connection`() {
        // what Clash clients show — mihomo's own `unified-delay`
        check(docOf(options)["unified-delay"]!!.jsonPrimitive.content == "true")
    }

    @Test
    fun `server resolvers go into the nameserver policy and pins into the top-level hosts`() {
        val doc = docOf(options, hinted("edge.node"), hinted("pinned.node", host = "192.0.2.11"))
        val dns = doc["dns"]!!.jsonObject
        check(dns["proxy-server-nameserver-policy"]!!.jsonObject["edge.node"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("tcp://192.0.2.10:39321"))
        // every other node server keeps the app's list
        check(dns["proxy-server-nameserver"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf("223.5.5.5", "119.29.29.29"))
        // top-level hosts — mihomo v1.19 silently ignores `dns.hosts`
        check(doc["hosts"]!!.jsonObject == buildJsonObject { put("pinned.node", "192.0.2.11") })
        check("hosts" !in dns)
    }

    @Test
    fun `user overrides land in the top-level hosts and win over a pinned address`() {
        val doc = docOf(
            options.copy(dnsOverrides = listOf(DnsOverrideEntry(id = "u", domains = "pinned.node, mine.example", ip = "10.9.9.9"))),
            hinted("pinned.node", host = "192.0.2.11"),
        )
        check(
            doc["hosts"]!!.jsonObject == buildJsonObject {
                put("pinned.node", "10.9.9.9")
                put("mine.example", "10.9.9.9")
            },
        ) { "${doc["hosts"]}" }
        check("hosts" !in doc["dns"]!!.jsonObject)
    }

    @Test
    fun `nodes without a declared resolver add neither`() {
        val doc = docOf(options)
        check("hosts" !in doc && "proxy-server-nameserver-policy" !in doc["dns"]!!.jsonObject)
    }
}
