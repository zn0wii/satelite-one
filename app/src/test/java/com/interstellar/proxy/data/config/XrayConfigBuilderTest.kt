package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.DnsOverrideEntry
import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import com.interstellar.proxy.data.model.ServerDns
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Test

/**
 * Xray aborts the whole start on a duplicate outbound tag ("existing tag
 * found") — lock every mode against that class of error.
 */
class XrayConfigBuilderTest {

    private val nodes = listOf(
        ProxyNode(
            id = "1", name = "🇭🇰 香港 01", type = NodeType.VMESS,
            server = "hk1.example.com", port = 443, uuid = "uuid-1",
            tls = true, sni = "hk1.example.com",
        ),
        ProxyNode(
            id = "2", name = "🇸🇬 SG-02", type = NodeType.TROJAN,
            server = "sg2.example.net", port = 443, password = "pw", tls = true,
        ),
    )

    private fun outboundTags(mode: ConfigBuilder.OutboundMode, selected: String?): List<String> {
        val json = Json.parseToJsonElement(
            XrayConfigBuilder.build(
                nodes,
                ConfigBuilder.BuildOptions(mode = mode, selectedNodeTag = selected),
            ),
        ).jsonObject
        return json["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
    }

    @Test
    fun `rule mode with auto selection has no duplicate outbound tags`() {
        val tags = outboundTags(ConfigBuilder.OutboundMode.RULE, ConfigBuilder.AUTO_TAG)
        check(tags.size == tags.distinct().size) { "duplicate tags: ${tags.groupBy { it }.filterValues { it.size > 1 }.keys}" }
        check(tags.first() == "direct") { "balancer mode must lead with the freedom outbound" }
    }

    @Test
    fun `every mode emits unique outbound tags`() {
        for (mode in ConfigBuilder.OutboundMode.entries) {
            for (selected in listOf(null, ConfigBuilder.AUTO_TAG, "🇸🇬 SG-02")) {
                val tags = outboundTags(mode, selected)
                check(tags.size == tags.distinct().size) {
                    "mode=$mode selected=$selected duplicate tags: ${tags.groupBy { it }.filterValues { it.size > 1 }.keys}"
                }
            }
        }
    }

    private fun routingRules(opts: ConfigBuilder.BuildOptions): List<JsonObject> =
        Json.parseToJsonElement(XrayConfigBuilder.build(nodes, opts))
            .jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
            .map { it.jsonObject }

    @Test
    fun `overseas proxy routes geolocation-!cn through the balancer before cn direct`() {
        val rules = routingRules(ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.RULE))
        // default build (auto → balancer): overseas rule must carry the balancer tag
        val overseas = rules.filter { r -> r["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:geolocation-!cn" } == true }
        check(overseas.isEmpty()) { "overseas rule must be opt-in" }

        val enabled = routingRules(
            ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.RULE, overseasProxy = true),
        )
        val overseasOn = enabled.filter { r ->
            r["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:geolocation-!cn" } == true
        }
        check(overseasOn.size == 1) { "geolocation-!cn rule missing/duplicated" }
        check(overseasOn.single()["balancerTag"]!!.jsonPrimitive.content == "auto-bal") { "rides the balancer" }
        val overseasIdx = enabled.indexOf(overseasOn.single())
        val cnIdx = enabled.indexOfFirst { r -> r["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:cn" } == true }
        check(cnIdx < 0 || overseasIdx < cnIdx) { "overseas rule must match before the CN bypass" }
    }

    @Test
    fun `fallback direct sends unmatched traffic to the freedom outbound`() {
        val rules = routingRules(
            ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.RULE, fallbackDirect = true),
        )
        val last = rules.last()
        check(last["outboundTag"]!!.jsonPrimitive.content == "direct") {
            "catch-all must be direct, got ${last["outboundTag"]}"
        }
        // global mode keeps the proxy catch-all regardless of the fallback
        val global = routingRules(
            ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.GLOBAL, fallbackDirect = true),
        )
        check("balancerTag" in global.last() || global.last()["outboundTag"]!!.jsonPrimitive.content == "proxy") {
            "global catch-all must stay proxied"
        }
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
        Json.parseToJsonElement(XrayConfigBuilder.build(nodes + extra, opts)).jsonObject

    private fun JsonObject.tag(): String = this["tag"]!!.jsonPrimitive.content

    private fun outboundsOf(doc: JsonObject): Map<String, JsonObject> =
        doc["outbounds"]!!.jsonArray.associate { it.jsonObject.tag() to it.jsonObject }

    private fun dnsServersOf(doc: JsonObject): List<JsonObject> =
        doc["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }

    private fun sockopt(outbound: JsonObject): JsonObject? = outbound["streamSettings"]?.jsonObject?.get("sockopt")?.jsonObject

    @Test
    fun `server resolvers become dns entries answering only their own names`() {
        val servers = dnsServersOf(docOf(ConfigBuilder.BuildOptions(), hinted("edge.node")))
        val dedicated = servers.filter { it["tag"]?.jsonPrimitive?.content == "direct-dns" }
        check(
            dedicated.size == 1 && dedicated.single() == buildJsonObject {
                put("address", "tcp://192.0.2.10:39321")
                putJsonArray("domains") { add("edge.node") }
                put("skipFallback", true)
                put("tag", "direct-dns")
            },
        ) { "$dedicated" }
        // the generic domestic entry no longer claims the name, the others it still does
        val generic = servers.first { it["address"]!!.jsonPrimitive.content == "223.5.5.5" }["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        check("domain:edge.node" !in generic && "domain:hk1.example.com" in generic) { "$generic" }
    }

    @Test
    fun `pinned addresses land in dns hosts and the user's rows win`() {
        val pinned = hinted("pinned.node", host = "192.0.2.11")
        val doc = docOf(ConfigBuilder.BuildOptions(), pinned)
        check(doc["dns"]!!.jsonObject["hosts"]!!.jsonObject == buildJsonObject { put("pinned.node", "192.0.2.11") })
        // a pinned name is settled — it needs no resolver entry
        check(dnsServersOf(doc).none { "tag" in it })
        val user = docOf(
            ConfigBuilder.BuildOptions(dnsOverrides = listOf(DnsOverrideEntry(id = "u", domains = "pinned.node, mine.example", ip = "10.9.9.9"))),
            pinned,
        )
        check(
            user["dns"]!!.jsonObject["hosts"]!!.jsonObject == buildJsonObject {
                put("pinned.node", "10.9.9.9")
                put("mine.example", "10.9.9.9")
            },
        )
    }

    @Test
    fun `resolver traffic of node servers egresses direct`() {
        val rules = docOf(ConfigBuilder.BuildOptions(), hinted("edge.node"))["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        // right behind the tunnel's DNS hijack, ahead of every user rule
        check(rules[0]["outboundTag"]!!.jsonPrimitive.content == "dns-out")
        check(rules[1] == buildJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add("direct-dns") }
            put("outboundTag", "direct")
        }) { "${rules[1]}" }
        check(rules[2]["ip"] != null) { "the first built-in rule must follow: ${rules[2]}" }
    }

    @Test
    fun `hinted outbounds resolve their server through the built-in dns`() {
        // left alone, Xray hands the server name to the system resolver, which
        // has never heard of an airport's private name
        val outbounds = outboundsOf(docOf(ConfigBuilder.BuildOptions(), hinted("edge.node")))
        check(sockopt(outbounds["n|🚀 edge.node"]!!)?.get("domainStrategy")?.jsonPrimitive?.content == "UseIP")
        check(sockopt(outbounds["n|🇭🇰 香港 01"]!!) == null)
        // the same when the node is the one baked in as "proxy"
        val baked = outboundsOf(docOf(ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.GLOBAL, selectedNodeTag = "🚀 edge.node"), hinted("edge.node")))
        check(sockopt(baked["proxy"]!!)?.get("domainStrategy")?.jsonPrimitive?.content == "UseIP")
    }

    @Test
    fun `the direct outbound the resolver rule needs exists once in every mode`() {
        val hinted = arrayOf(hinted("edge.node"))
        for (mode in ConfigBuilder.OutboundMode.entries) {
            for (selected in listOf(null, ConfigBuilder.AUTO_TAG, "🇸🇬 SG-02", "🚀 edge.node")) {
                val tags = outboundsOf(docOf(ConfigBuilder.BuildOptions(mode = mode, selectedNodeTag = selected), *hinted)).keys.toList()
                check(tags.size == tags.distinct().size) { "mode=$mode selected=$selected tags=$tags" }
                check(tags.count { it == "direct" } == 1) { "mode=$mode selected=$selected tags=$tags" }
                // Xray's default outbound is outbounds[0]: a baked-in node stays first
                if (mode == ConfigBuilder.OutboundMode.GLOBAL && selected in listOf("🇸🇬 SG-02", "🚀 edge.node")) {
                    check(tags.first() == "proxy") { "mode=$mode selected=$selected tags=$tags" }
                }
            }
        }
    }

    @Test
    fun `nodes without a declared resolver change nothing`() {
        val doc = docOf(ConfigBuilder.BuildOptions())
        check(dnsServersOf(doc).size == 2 && "hosts" !in doc["dns"]!!.jsonObject)
        check(doc["routing"]!!.jsonObject["rules"]!!.jsonArray.none { rule ->
            rule.jsonObject["inboundTag"]?.jsonArray?.any { it.jsonPrimitive.content == "direct-dns" } == true
        })
        // global mode with a baked-in node still has no freedom outbound
        check("direct" !in outboundsOf(docOf(ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.GLOBAL, selectedNodeTag = "🇸🇬 SG-02"))))
    }
}
