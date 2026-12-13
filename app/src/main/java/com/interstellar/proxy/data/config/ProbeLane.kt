package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.ProxyNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * The config's probe lane: a loopback-only mixed inbound carrying one
 * account per node outbound, and a route rule per account sending it out
 * through that node. The app uses it to measure a node's unified delay
 * itself — two requests over one connection, the second timed (see
 * [com.interstellar.proxy.core.UnifiedDelay]) — because sing-box's delay API
 * always measures a cold request. Rules match on `inbound` + `auth_user`,
 * ahead of every user rule, so they neither disturb user traffic nor get
 * overridden by it.
 *
 * Every generated sing-box config carries one; the app reads the lane of the
 * *running* core back off the config on disk ([ofConfig]), so a lane of a
 * previous run (stale port, stale secret) is never used.
 */
data class ProbeLane(
    val port: Int,
    /** Password shared by the accounts; the outbound tag is the username. */
    val secret: String,
) {
    companion object {
        const val INBOUND_TAG = "probe-in"

        /** Port of last resort, used only when the OS won't hand out a free one. */
        const val FALLBACK_PORT = 26487

        /**
         * A lane for one config generation: a port the OS hands out as free
         * right now — as long as this config configures no other listener on
         * it — and a fresh secret, so a lane of a previous config can never
         * be reached by a stale client.
         */
        fun allocate(vararg takenPorts: Int): ProbeLane {
            val taken = takenPorts.filter { it > 0 }.toSet()
            repeat(8) {
                val port = freeLoopbackPort() ?: return@repeat
                if (port !in taken) return ProbeLane(port, newSecret())
            }
            return ProbeLane(FALLBACK_PORT, newSecret())
        }

        /** The lane an active sing-box config declares; null when it has none (raw / older config). */
        fun ofConfig(config: String?): ProbeLane? = runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(config ?: return null)
                as? JsonObject ?: return null
            val inbounds = root["inbounds"] as? JsonArray ?: return null
            val lane = inbounds.firstOrNull { (it as? JsonObject)?.get("tag")?.jsonPrimitive?.content == INBOUND_TAG }
                as? JsonObject ?: return null
            val port = lane["listen_port"]?.jsonPrimitive?.intOrNull ?: return null
            val secret = (lane["users"] as? JsonArray)
                ?.firstOrNull { (it as? JsonObject)?.get("password") != null }
                ?.let { (it as JsonObject)["password"]!!.jsonPrimitive.content }
                ?: return null
            ProbeLane(port, secret)
        }.getOrNull()

        private fun freeLoopbackPort(): Int? = runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrNull()

        private fun newSecret(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
