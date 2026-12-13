package com.interstellar.proxy.data.model

import kotlinx.serialization.json.Json
import org.junit.Test

/**
 * Ported from satelite-proxy's domain/server_dns.rs tests — the nameserver
 * grammar is mihomo's, so the shapes airports actually publish must keep
 * parsing identically on both apps.
 */
class ServerDnsTest {

    private fun parse(url: String): DnsServerSpec = parseDnsServerUrl(url) ?: error("must parse: $url")

    @Test
    fun `parses mihomo nameserver grammar`() {
        // The shapes airports actually publish in proxy-server-nameserver.
        val doh = parse("https://pb-dns.example.com:8443/dns-query/t0ken#DIRECT")
        check(doh.transport == DnsTransport.HTTPS)
        check(doh.host == "pb-dns.example.com")
        check(doh.port == 8443)
        check(doh.path == "/dns-query/t0ken")
        check(doh.url == "https://pb-dns.example.com:8443/dns-query/t0ken")

        val tcp = parse("tcp://192.0.2.10:39321")
        check(tcp.transport == DnsTransport.TCP)
        check(tcp.host == "192.0.2.10")
        check(tcp.port == 39321)
        check(tcp.portOrDefault == 39321)
        check(tcp.url == "tcp://192.0.2.10:39321")

        // Bare IP is plain UDP on the default port; the port field is absent.
        val udp = parse(" 223.5.5.5 ")
        check(udp.transport == DnsTransport.UDP)
        check(udp.host == "223.5.5.5")
        check(udp.port == null)
        check(udp.portOrDefault == 53)
        check(udp.url == "udp://223.5.5.5")

        check(parse("https://dns.alidns.com/dns-query").port == null)
        check(parse("https://dns.alidns.com/dns-query").portOrDefault == 443)
        check(parse("https://1.1.1.1").path == null)
        val h3 = parse("h3://dns.quic.example/dns-query")
        check(h3.transport == DnsTransport.HTTPS)
        check(h3.path == "/dns-query")
        check(parse("tls://1.1.1.1:853").transport == DnsTransport.TLS)
        check(parse("tcp+tls://dot.example").transport == DnsTransport.TLS)
        check(parse("quic://doq.example").transport == DnsTransport.QUIC)
        check(parse("udp://dns.example:5353").transport == DnsTransport.UDP)
        // Transport defaults: 53 plain DNS, 853 DoT / DoQ, 443 DoH.
        check(parse("tls://dot.example").portOrDefault == 853)
        check(parse("quic://doq.example").portOrDefault == 853)
        check(parse("tcp://dns.example").portOrDefault == 53)
        // A query-only path is normalized to a leading slash.
        check(parse("https://doh.example?dns=1").path == "/?dns=1")
    }

    @Test
    fun `parses ipv6 servers`() {
        val bracketed = parse("tcp://[2001:db8::1]:5353")
        check(bracketed.host == "2001:db8::1")
        check(bracketed.port == 5353)
        check(bracketed.url == "tcp://[2001:db8::1]:5353")
        // Unbracketed IPv6 has several colons: all of it is the address.
        val bare = parse("udp://2001:db8::2")
        check(bare.host == "2001:db8::2")
        check(bare.port == null)
    }

    @Test
    fun `rejects non server entries`() {
        for (url in listOf(
            "", "   ", "#DIRECT", "system", "system://", "dhcp://en0", "rcode://success", "https://",
            "tcp://1.2.3.4:0", "tcp://1.2.3.4:70000", "tcp://1.2.3.4:notaport", "tcp://[not-ipv6]:53",
            "tcp://[2001:db8::1", "tcp://a b", "tcp://host/path", "https://dns.example/a b", "System", "tcp://",
        )) {
            check(parseDnsServerUrl(url) == null) { "must reject: '$url'" }
        }
    }

    @Test
    fun `drops the proxy suffix`() {
        // `#adapter` names the proxy mihomo would send the query through —
        // a node-server lookup can only ever be dialed direct.
        val spec = parse("tcp://1.2.3.4:53#PROXY GROUP NAME")
        check(spec.host == "1.2.3.4")
        check(spec.port == 53)
    }

    @Test
    fun `ranking prefers ip literal then encrypted`() {
        val dns = ServerDns.of(
            listOf(
                "https://pb-dns.example.com:8443/dns-query/t0ken",
                "tcp://192.0.2.10:39321",
                "223.5.5.5",
            ),
            null,
        )!!
        val ranked = dns.rankedSpecs().map { it.host }
        // IP-literal first (no bootstrap hostname to poison); within that
        // class both are plaintext, so subscription order decides.
        check(ranked == listOf("192.0.2.10", "223.5.5.5", "pb-dns.example.com")) { "$ranked" }
        // Original order is untouched for cores that race every entry.
        check(dns.specs().map { it.host } == listOf("pb-dns.example.com", "192.0.2.10", "223.5.5.5"))
    }

    @Test
    fun `ranking puts encrypted ahead of plaintext in the same class`() {
        val dns = ServerDns.of(
            listOf("tcp://1.2.3.4:53", "tls://1.2.3.4:853", "tls://dot.example.com"),
            null,
        )!!
        check(dns.rankedSpecs().map { it.key() } == listOf("tls|1.2.3.4|853|", "tcp|1.2.3.4|53|", "tls|dot.example.com|853|"))
        check(dns.preferredSpec()!!.key() == "tls|1.2.3.4|853|")
    }

    @Test
    fun `constructor drops unusable input`() {
        check(ServerDns.of(emptyList(), null) == null)
        check(ServerDns.of(listOf("system", "garbage://x"), "not-an-ip") == null)
        val dns = ServerDns.of(listOf("system", "tcp://1.2.3.4:53"), "192.0.2.11")!!
        check(dns.nameservers == listOf("tcp://1.2.3.4:53"))
        check(dns.host == "192.0.2.11")
        check(!dns.isEmpty)
    }

    @Test
    fun `ip literal detection tolerates bracketed ipv6 and never resolves`() {
        check(isIpLiteral("1.2.3.4"))
        check(isIpLiteral("2001:db8::1"))
        check(isIpLiteral("[2001:db8::1]"))
        check(!isIpLiteral("edge.node"))
        check(!isIpLiteral(""))
        check(!isIpLiteral("1.2.3.256"))
        check(!isIpLiteral("[2001:db8::1"))
    }

    @Test
    fun `a hint never applies to an ip literal server`() {
        val dns = ServerDns.of(listOf("tcp://1.2.3.4:53"), null)!!
        fun node(server: String) = ProxyNode(id = "n", name = "n", type = NodeType.VLESS, server = server, port = 443, serverDns = dns)
        check(node("edge.node").serverDnsHint() == dns)
        check(node("192.0.2.11").serverDnsHint() == null)
        check(node("[2001:db8::1]").serverDnsHint() == null)
    }

    @Test
    fun `round trips through the node model's json`() {
        val dns = ServerDns.of(listOf("tcp://1.2.3.4:53"), null)!!
        val json = Json.encodeToString(ServerDns.serializer(), dns)
        // an absent pin takes no key — stored nodes stay as small as before
        check(json == """{"nameservers":["tcp://1.2.3.4:53"]}""") { json }
        check(Json.decodeFromString<ServerDns>(json) == dns)
        // stored subscriptions predate the field — a node without it must still decode
        val legacy = """{"id":"n","name":"n","type":"VLESS","server":"edge.node","port":443,"network":"tcp","tls":false}"""
        check(Json.decodeFromString<ProxyNode>(legacy).serverDns == null)
        // and one with it survives the store
        val hinted = ProxyNode(id = "n", name = "n", type = NodeType.VLESS, server = "edge.node", port = 443, serverDns = dns)
        check(Json.decodeFromString<ProxyNode>(Json.encodeToString(ProxyNode.serializer(), hinted)) == hinted)
    }
}
