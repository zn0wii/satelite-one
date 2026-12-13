package com.interstellar.proxy.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test

/**
 * A latency probe is a connection like any other as far as the core is
 * concerned. These are the shapes the cores actually report — mihomo's were
 * read off a live v1.19.30 `/connections` through a listener named
 * `probe-in`, sing-box's off libbox and its REST API.
 */
class ProbeTrafficTest {

    private fun clashEntry(metadata: JsonObject, rule: String = "Match", rulePayload: String = "") = buildJsonObject {
        put("id", "c-1")
        put("rule", rule)
        put("rulePayload", rulePayload)
        put("metadata", metadata)
        put("upload", "0")
        put("download", "0")
    }

    @Test
    fun `sing-box probes are told apart by inbound, type or matched rule`() {
        check(ProbeTraffic.isProbe("probe-in", null, null)) { "libbox exposes the inbound tag" }
        check(ProbeTraffic.isProbe(null, "mixed/probe-in", null)) { "REST reports the inbound in the type" }
        check(
            ProbeTraffic.isProbe(
                "tun-in", "tun/tun-in",
                "inbound=probe-in auth_user=🚀 node => route(outbound=🚀 node)",
            ),
        )
    }

    @Test
    fun `user traffic is never a probe`() {
        for ((inbound, type, rule) in listOf(
            Triple("mixed-in", "mixed/mixed-in", "inbound=mixed-in => route(outbound=手动选择)"),
            Triple("tun-in", "tun/tun-in", "domain_suffix=example.com => route(outbound=direct)"),
            Triple("mixed-in", "http/mixed-in", "ip_is_private => route(outbound=direct)"),
            Triple(null, null, null),
            // a look-alike tag, or the lane named anywhere but as the inbound
            Triple("probe-in-2", "mixed/probe-in-2", "inbound=probe-in-2 auth_user=x => route(outbound=x)"),
            Triple("mixed-in", "mixed/mixed-in", "domain_suffix=probe-in => route(outbound=direct)"),
        )) {
            check(!ProbeTraffic.isProbe(inbound, type, rule)) { "$inbound / $type / $rule" }
        }
    }

    @Test
    fun `mihomo snapshots name the listener in metadata and match rule InName`() {
        val metadata = buildJsonObject {
            put("type", "HTTP")
            put("inboundName", "probe-in")
            put("inboundUser", "node-a")
            put("inboundPort", "18193")
        }
        check(ProbeTraffic.isProbe(clashEntry(metadata, rule = "InName", rulePayload = "probe-in")))
        // either sign on its own
        check(ProbeTraffic.isProbe(clashEntry(metadata, rule = "Match")))
        check(ProbeTraffic.isProbe(clashEntry(buildJsonObject { put("type", "Socks5") }, rule = "InName", rulePayload = "probe-in")))
    }

    @Test
    fun `mihomo user traffic is never a probe`() {
        // `metadata.type` is the protocol spoken — HTTP / Socks5 — never the listener
        val throughMixed = buildJsonObject {
            put("type", "HTTP")
            put("inboundName", "mixed-in")
            put("inboundIP", "127.0.0.1")
        }
        check(!ProbeTraffic.isProbe(clashEntry(throughMixed, rule = "InName", rulePayload = "mixed-in")))
        check(!ProbeTraffic.isProbe(clashEntry(throughMixed)))
        // a payload that merely starts with the tag
        check(!ProbeTraffic.isProbe(clashEntry(throughMixed, rule = "InName", rulePayload = "probe-in-2")))
        // tun traffic carries no inbound name at all
        check(!ProbeTraffic.isProbe(clashEntry(buildJsonObject { put("type", "Tun") }, rule = "GeoIP", rulePayload = "CN")))
    }

    @Test
    fun `an entry that is not shaped like a connection is not a probe`() {
        check(!ProbeTraffic.isProbe(buildJsonObject { put("id", "c-1") }))
        check(!ProbeTraffic.isProbe(buildJsonObject { put("metadata", "probe-in") }))
    }
}
