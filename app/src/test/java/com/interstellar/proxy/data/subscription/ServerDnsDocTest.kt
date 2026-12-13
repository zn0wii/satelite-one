package com.interstellar.proxy.data.subscription

import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Airports hand out private node hostnames that only their own DNS answers;
 * the document says so in `dns.proxy-server-nameserver` (with optional
 * per-domain overrides) and top-level `hosts`. Dropping it left every such
 * node dead at dial time (`lookup edge.node: NXDOMAIN`). Ported from
 * satelite-proxy's subscription/clash.rs tests.
 */
class ServerDnsDocTest {

    private fun hintOf(yaml: String, name: String) = ClashParser.parseClashYaml(yaml)
        .first { it.name == name }
        .serverDns

    @Test
    fun `folds proxy server resolvers into nodes`() {
        val yaml = """
            mixed-port: 7890
            dns:
              enable: true
              nameserver: [223.5.5.5]
              proxy-server-nameserver:
                - udp://1.2.3.4:53
              proxy-server-nameserver-policy:
                edge.node:
                  - https://pb-dns.example.com:8443/dns-query/t0ken#DIRECT
                  - tcp://192.0.2.10:39321
                +.other.example: tls://10.0.0.1
            proxies:
              - {name: AT, type: anytls, server: edge.node, port: 22107, password: p}
              - {name: BY-IP, type: anytls, server: 192.0.2.11, port: 22108, password: p}
              - {name: DEFAULT, type: trojan, server: plain.example, port: 443, password: p}
              - {name: WILD, type: trojan, server: a.other.example, port: 443, password: p}
        """.trimIndent()
        val at = hintOf(yaml, "AT") ?: error("policy-covered server carries a hint")
        // The policy entry wins over the document-wide list, in the
        // subscription's order and spelling (fragments included).
        check(
            at.nameservers == listOf(
                "https://pb-dns.example.com:8443/dns-query/t0ken#DIRECT",
                "tcp://192.0.2.10:39321",
            ),
        ) { "${at.nameservers}" }
        check(at.host == null)
        // IP-literal servers have nothing to resolve.
        assertNull(hintOf(yaml, "BY-IP"))
        // No policy match → the document-wide list.
        check(hintOf(yaml, "DEFAULT")!!.nameservers == listOf("udp://1.2.3.4:53"))
        // `+.suffix` covers the domain and its subdomains.
        check(hintOf(yaml, "WILD")!!.nameservers == listOf("tls://10.0.0.1"))
    }

    @Test
    fun `pins hosts rows naming node servers`() {
        val yaml = """
            hosts:
              edge.node: 192.0.2.11
              'example.com':
                - 1.1.1.1
                - not-an-ip
              unrelated.example: 9.9.9.9
              '*.wild.example': 2.2.2.2
            proxies:
              - {name: A, type: anytls, server: Edge.Node., port: 1, password: p}
              - {name: B, type: anytls, server: example.com, port: 1, password: p}
              - {name: C, type: anytls, server: x.wild.example, port: 1, password: p}
              - {name: D, type: anytls, server: y.x.wild.example, port: 1, password: p}
        """.trimIndent()
        fun byName(name: String) = ClashParser.parseClashYaml(yaml).first { it.name == name }
        // Hostname comparison is case-insensitive and ignores the root dot.
        check(byName("A").serverDns!!.host == "192.0.2.11")
        // A list value yields its first real address.
        check(byName("B").serverDns!!.host == "1.1.1.1")
        // Wildcard rows match like mihomo's: one label, no deeper.
        check(byName("C").serverDns!!.host == "2.2.2.2")
        assertNull(byName("D").serverDns)
        for (node in ClashParser.parseClashYaml(yaml)) {
            check(node.serverDns?.nameservers.isNullOrEmpty())
        }
    }

    @Test
    fun `declarations without usable resolvers leave nodes bare`() {
        val yaml = """
            dns:
              enable: true
              nameserver: [223.5.5.5]
              proxy-server-nameserver: [system, "dhcp://en0", "garbage://x", "tcp://1.2.3.4:0"]
            proxies:
              - {name: A, type: anytls, server: edge.node, port: 1, password: p}
        """.trimIndent()
        // Nothing a core could dial → no hint, the node resolves through the
        // app's own DNS settings like any other.
        assertNull(hintOf(yaml, "A"))
    }

    @Test
    fun `plain documents declare no server resolvers`() {
        val yaml = "proxies:\n  - {name: A, type: anytls, server: edge.node, port: 1, password: p}\n"
        assertNull(hintOf(yaml, "A"))
        assertNull(ServerDnsDoc.extract(yaml))
        assertNull(ServerDnsDoc.extract("vless://uuid@example.com:443?security=tls#x"))
        // the ordinary `nameserver` list resolves websites, not node servers
        assertNull(ServerDnsDoc.extract("dns:\n  nameserver: [223.5.5.5]\nproxies: []\n"))
    }

    @Test
    fun `policy keys follow mihomo domain matching`() {
        fun resolvers(policy: String, server: String): List<String> {
            val yaml = "dns:\n" +
                "  proxy-server-nameserver:\n" +
                "    - tcp://9.9.9.9:53\n" +
                "  proxy-server-nameserver-policy:\n" +
                policy +
                "proxies:\n" +
                "  - {name: A, type: anytls, server: $server, port: 1, password: p}\n"
            return hintOf(yaml, "A")?.nameservers ?: emptyList()
        }
        fun of(ip: String) = listOf("tcp://$ip:53")
        // No entry covers the server → the document-wide list.
        check(resolvers("    other.example: [tcp://1.1.1.1:53]\n", "a.example") == of("9.9.9.9"))
        // Exact beats `+.`.
        check(
            resolvers("    '+.example': [tcp://2.2.2.2:53]\n    a.example: [tcp://1.1.1.1:53]\n", "a.example") == of("1.1.1.1"),
        )
        check(resolvers("    '+.example': [tcp://2.2.2.2:53]\n", "a.example") == of("2.2.2.2"))
        // `*.` stands for exactly one label, the hostname's own included.
        check(resolvers("    '*.example': [tcp://3.3.3.3:53]\n", "a.example") == of("3.3.3.3"))
        check(resolvers("    '*.example': [tcp://3.3.3.3:53]\n", "example") == of("9.9.9.9"))
        check(resolvers("    '*.example': [tcp://3.3.3.3:53]\n", "b.a.example") == of("9.9.9.9"))
        // Against `+.` the wildcard key is the more specific match, as in
        // mihomo's trie.
        check(
            resolvers("    '*.example': [tcp://3.3.3.3:53]\n    '+.example': [tcp://2.2.2.2:53]\n", "a.example") == of("3.3.3.3"),
        )
        // A bare leading dot covers subdomains only.
        check(resolvers("    '.example': [tcp://4.4.4.4:53]\n", "b.a.example") == of("4.4.4.4"))
        check(resolvers("    '.example': [tcp://4.4.4.4:53]\n", "example") == of("9.9.9.9"))
        check(resolvers("    '+.example': [tcp://2.2.2.2:53]\n", "b.a.example") == of("2.2.2.2"))
        // Wildcards may sit at any label; more literal labels win.
        check(resolvers("    'b.*.example': [tcp://5.5.5.5:53]\n", "b.a.example") == of("5.5.5.5"))
        check(resolvers("    'b.*.example': [tcp://5.5.5.5:53]\n", "c.a.example") == of("9.9.9.9"))
        check(
            resolvers("    '*.example': [tcp://3.3.3.3:53]\n    'b.*.example': [tcp://5.5.5.5:53]\n", "b.a.example") == of("5.5.5.5"),
        )
        // A key may list several patterns.
        check(resolvers("    'other.example,+.example': [tcp://6.6.6.6:53]\n", "b.a.example") == of("6.6.6.6"))
        // A single scalar value stands for a one-element list.
        check(resolvers("    a.example: tcp://8.8.8.8:53\n", "a.example") == of("8.8.8.8"))
        // Keys that can't be evaluated against one hostname never match.
        for (pattern in listOf("geosite:cn", "rule-set:private", "a.*b.example", "a+.example", "*.a.example")) {
            check(resolvers("    '$pattern': [tcp://7.7.7.7:53]\n", "a.example") == of("9.9.9.9")) { pattern }
        }
    }

    @Test
    fun `apply leaves nodes without a hint untouched and reports nothing gained twice`() {
        val doc = ServerDnsDoc.extract("dns:\n  proxy-server-nameserver: [tcp://1.2.3.4:53]\nproxies: []\n")!!
        fun node(server: String) = ProxyNode(id = server, name = server, type = NodeType.ANYTLS, server = server, port = 1)
        val bare = listOf(node("192.0.2.11"))
        check(doc.apply(bare) == bare)
        val once = doc.apply(listOf(node("edge.node")))
        check(once.all { it.serverDns != null })
        // folding again changes nothing (the backfill runs on stored nodes)
        check(doc.apply(once) == once)
    }
}
