package com.interstellar.proxy.core

import com.interstellar.proxy.data.config.ProbeLane
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Telling the app's own latency probes apart from user traffic.
 *
 * A probe goes through the core like any proxied connection — it enters
 * through the config's probe lane ([ProbeLane]) — so the core lists it like
 * one. It is short-lived with few bytes, just what a "failed request"
 * heuristic looks for, and it is not user traffic: letting it through would
 * count every speed test against the node it measured.
 */
object ProbeTraffic {
    /**
     * Whether a connection is a probe. Each core names the inbound its own
     * way:
     *
     * - sing-box: the inbound tag itself (libbox `Connection.inbound`), or
     *   in the type (`mixed/probe-in`); the matched rule is spelled out as
     *   `inbound=probe-in auth_user=… => route(…)`;
     * - mihomo: `metadata.inboundName` of a `/connections` entry, and the
     *   matched rule as `rule: InName` + `rulePayload: probe-in` (its
     *   `metadata.type` is only `HTTP` / `Socks5` — the protocol spoken, not
     *   the listener).
     */
    fun isProbe(inbound: String?, inboundType: String?, rule: String?): Boolean {
        val tag = ProbeLane.INBOUND_TAG
        return inbound == tag ||
            inboundType?.endsWith("/$tag") == true ||
            rule?.startsWith("inbound=$tag ") == true
    }

    /** [isProbe] for an entry of the Clash REST `/connections` snapshot. */
    fun isProbe(entry: JsonObject): Boolean {
        val metadata = entry["metadata"] as? JsonObject
        val inboundName = text(metadata, "inboundName")
        return isProbe(
            inbound = inboundName,
            inboundType = text(metadata, "type"),
            rule = text(entry, "rule"),
        ) ||
            // mihomo reports the matched rule by type and payload
            (text(entry, "rule") == "InName" && text(entry, "rulePayload") == ProbeLane.INBOUND_TAG)
    }

    /** Content of a scalar member; null when absent. */
    private fun text(obj: JsonObject?, key: String): String? = (obj?.get(key) as? JsonPrimitive)?.content
}
