package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.net.ServerSocket

/**
 * The app reaches the running core's probe lane through the port and secret
 * of the config that core was started with — a lane read back wrong sends
 * every latency probe to a dead port or a refused account.
 */
class ProbeLaneTest {

    private val nodes = listOf(
        ProxyNode(id = "1", name = "🇭🇰 香港 01", type = NodeType.VMESS, server = "hk1.example.com", port = 443, uuid = "uuid-1"),
    )

    private val options = ConfigBuilder.BuildOptions(mode = ConfigBuilder.OutboundMode.RULE, adBlock = false, bypassCn = false)

    @Test
    fun `allocates a port that is free right now and a fresh secret`() {
        val a = ProbeLane.allocate()
        val b = ProbeLane.allocate()
        check(a.port in 1..65535)
        val hex32 = Regex("[0-9a-f]{32}")
        check(a.secret.matches(hex32) && b.secret.matches(hex32)) { "secret is 16 random bytes in hex" }
        check(a.secret != b.secret) { "a lane of a previous config must never be reachable by a stale client" }

        // never one of the config's other listeners
        ServerSocket(0).use { held ->
            val lane = ProbeLane.allocate(held.localPort, 0, -1)
            check(lane.port != held.localPort)
        }
        // the port the OS handed out can be bound at once — the core has to listen on it
        ServerSocket(a.port).use { }
    }

    @Test
    fun `the lane reads back off the config it was generated into`() {
        val lane = ProbeLane(port = 26487, secret = "s3cret")
        val config = ConfigBuilder.build(nodes, options.copy(probe = lane))
        check(ProbeLane.ofConfig(config) == lane)
        // the secret is in the config in the clear: the app has to send it
        check(config.contains("\"password\":\"s3cret\""))
    }

    @Test
    fun `configs without a usable lane have none`() {
        check(ProbeLane.ofConfig(null) == null)
        check(ProbeLane.ofConfig("") == null)
        check(ProbeLane.ofConfig("not json") == null)
        // generated without the option, and by the cores that have no lane
        check(ProbeLane.ofConfig(ConfigBuilder.build(nodes, options)) == null)
        check(ProbeLane.ofConfig(MihomoConfigBuilder.build(nodes, options)) == null)
        check(ProbeLane.ofConfig("""{"inbounds":[{"type":"mixed","tag":"other-in","listen_port":1,"users":[{"username":"a","password":"p"}]}]}""") == null)
        // no accounts, or no port to reach them on
        check(ProbeLane.ofConfig("""{"inbounds":[{"type":"mixed","tag":"probe-in","listen":"127.0.0.1","listen_port":1,"users":[]}]}""") == null)
        check(ProbeLane.ofConfig("""{"inbounds":[{"type":"mixed","tag":"probe-in","users":[{"username":"a","password":"p"}]}]}""") == null)
    }

    @Test
    fun `the generated lane is what the builder was asked for`() {
        val lane = ProbeLane.allocate()
        val inbounds = Json.parseToJsonElement(ConfigBuilder.build(nodes, options.copy(probe = lane)))
            .jsonObject["inbounds"]!!.jsonArray.map { it.jsonObject }
        val probeIn = inbounds.single { it["tag"]!!.jsonPrimitive.content == ProbeLane.INBOUND_TAG }
        check(probeIn["listen_port"]!!.jsonPrimitive.int == lane.port)
        check(probeIn["users"]!!.jsonArray.single().jsonObject["password"]!!.jsonPrimitive.content == lane.secret)
    }
}
