package com.interstellar.proxy.data.subscription

import com.interstellar.proxy.data.subscription.SubscriptionQr.Draft
import org.junit.Test
import java.net.URLEncoder

/**
 * QR payload routing: bare subscription URLs and the client deep links that
 * wrap them go to the URL importer, share links / config text to the text one.
 */
class SubscriptionQrTest {

    private val subUrl = "https://airport.com/api/v1/client/subscribe?token=abc&flag=clash"

    private fun classify(raw: String) = SubscriptionQr.classify(raw)!!

    /** encodeURIComponent-style: space → %20, '+' → %2B. */
    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    @Test
    fun `bare https link is a subscription url`() {
        check(classify("  $subUrl\n") == Draft.Url(subUrl, null))
        check(classify("HTTP://airport.com/sub") == Draft.Url("HTTP://airport.com/sub", null))
    }

    @Test
    fun `clash install-config unwraps url and name`() {
        val link = "clash://install-config?url=${enc(subUrl)}&name=${enc("良心云")}"
        check(classify(link) == Draft.Url(subUrl, "良心云"))
    }

    @Test
    fun `sing-box import-remote-profile takes its name from the fragment`() {
        val link = "sing-box://import-remote-profile?url=${enc(subUrl)}#My%20Airport"
        check(classify(link) == Draft.Url(subUrl, "My Airport"))
    }

    @Test
    fun `stash and triple-slash surge links unwrap too`() {
        check(classify("stash://install/config?url=${enc(subUrl)}") == Draft.Url(subUrl, null))
        check(classify("surge:///install-config?url=${enc(subUrl)}") == Draft.Url(subUrl, null))
    }

    @Test
    fun `hiddify path-embedded url is unwrapped`() {
        check(classify("hiddify://import/${enc(subUrl)}#Name") == Draft.Url(subUrl, "Name"))
    }

    @Test
    fun `unencoded inner url keeps its own params`() {
        val link = "clash://install-config?url=$subUrl&name=Foo"
        check(classify(link) == Draft.Url(subUrl, "Foo"))
        check(classify("clash://install-config?url=$subUrl") == Draft.Url(subUrl, null))
    }

    @Test
    fun `double-encoded url is decoded until it is a whole uri`() {
        val link = "clash://install-config?url=${enc(enc(subUrl))}"
        check(classify(link) == Draft.Url(subUrl, null))
    }

    @Test
    fun `escapes inside an encoded url are not decoded again`() {
        val url = "https://airport.com/sub?token=a%2Bb%3D&x=1%202"
        check(classify("clash://install-config?url=${enc(url)}") == Draft.Url(url, null))
    }

    @Test
    fun `plus is a space in a name param but literal in a fragment`() {
        val form = URLEncoder.encode("My Airport", "UTF-8") // My+Airport
        check(classify("clash://install-config?url=${enc(subUrl)}&name=$form") == Draft.Url(subUrl, "My Airport"))
        check(classify("sing-box://import-remote-profile?url=${enc(subUrl)}#C++") == Draft.Url(subUrl, "C++"))
    }

    @Test
    fun `deep link wrapping a share link is unwrapped as text`() {
        val node = "vless://b7317ea7-4c64-4c3a-bb6d-5d3a2b1f9c11@hk.example.com:443?security=tls&sni=hk.example.com#hk"
        check(classify("hiddify://install-config?url=${enc(node)}") == Draft.Text(node))
        // encoded: a trailing #fragment is the deep link's own name, not the node's
        check(classify("hiddify://install-config?url=${enc(node)}#Profile") == Draft.Text(node))
    }

    @Test
    fun `raw wrapped share link keeps its literal plus and escapes`() {
        val node = "ss://YWVzLTI1Ni1nY206cGFzK3dvcmQ@1.2.3.4:8388/?plugin=obfs-local%3Bobfs%3Dhttp#node"
        check(classify("hiddify://install-config?url=$node") == Draft.Text(node))
    }

    @Test
    fun `double-encoded name is decoded too`() {
        val link = "clash://install-config?url=${enc(subUrl)}&name=${enc(enc("良心云"))}"
        check(classify(link) == Draft.Url(subUrl, "良心云"))
    }

    @Test
    fun `share links stay text`() {
        val links = listOf(
            "vless://b7317ea7-4c64-4c3a-bb6d-5d3a2b1f9c11@hk.example.com:443?security=tls&type=ws&host=a.b&path=%2Fws#hk",
            "trojan://pw@1.2.3.4:443?sni=a.b&type=grpc&serviceName=x#us",
            "hysteria2://pw@hy2.example.com:443?sni=a.b&obfs=salamander&obfs-password=k",
            "tuic://uuid:pw@tuic.example.com:443?sni=a.b&congestion_control=bbr",
            "anytls://pw@at.example.com:443?sni=a.b&insecure=1",
        )
        links.forEach { check(classify(it) == Draft.Text(it)) { it } }
        val list = links.joinToString("\n")
        check(classify(list) == Draft.Text(list))
    }

    @Test
    fun `http node link is not mistaken for a subscription url`() {
        val node = "http://user:pass@1.2.3.4:8080#name"
        check(classify(node) == Draft.Text(node))
    }

    @Test
    fun `config bodies stay text`() {
        val yaml = "proxies:\n  - name: hk\n    type: ss\n"
        check(classify(yaml) == Draft.Text(yaml.trim()))
        check(classify("vmess://eyJ2IjoiMiIsInBzIjoiaGsiLCJhZGQiOiJoLmV4YW1wbGUuY29tIiwicG9ydCI6IjQ0MyJ9") ==
            Draft.Text("vmess://eyJ2IjoiMiIsInBzIjoiaGsiLCJhZGQiOiJoLmV4YW1wbGUuY29tIiwicG9ydCI6IjQ0MyJ9"))
    }

    @Test
    fun `multi-line payload is never a subscription url`() {
        val two = "$subUrl\n$subUrl"
        check(classify(two) == Draft.Text(two))
    }

    @Test
    fun `links without a usable payload fall back to text`() {
        listOf(
            "clash://install-config?url=",
            "weird://x",
            "hiddify://import/not-a-url",
            "hello world",
            "vless://uuid@host:443?url=",
        ).forEach { check(classify(it) == Draft.Text(it)) { it } }
    }

    @Test
    fun `blank payload is null`() {
        check(SubscriptionQr.classify("") == null)
        check(SubscriptionQr.classify("  \n ") == null)
    }
}
