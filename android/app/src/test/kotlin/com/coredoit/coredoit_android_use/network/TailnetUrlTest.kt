package com.coredoit.coredoit_android_use.network

import org.junit.Assert.*
import org.junit.Test

class TailnetUrlTest {
    @Test fun setupIsAnOfficialSingleNodeUrl() {
        val valid = "https://login.tailscale.com/f/funnel?node=example"
        assertTrue(TailnetUrl.setup(valid))
        assertFalse(TailnetUrl.login(valid))
        listOf(valid + "&redirect=x", valid + "#fragment", valid.replace("com/", "com.fake/"),
            "https://login.tailscale.com/a/abc").forEach { assertFalse(TailnetUrl.setup(it)) }
    }

    @Test fun onlyOfficialInteractiveLogin() {
        assertTrue(TailnetUrl.login("https://login.tailscale.com/a/sample"))
        assertTrue(TailnetUrl.login("https://controlplane.tailscale.com/a/abc-123"))
        listOf("http://login.tailscale.com/a/sample", "https://login.tailscale.com.fake.org/a/sample",
            "https://login.tailscale.com@fake.org/a/sample", "https://login.tailscale.com/a/../admin",
            "https://login.tailscale.com:9000/a/sample", "https://login.tailscale.com/a/sample#fragment")
            .forEach { assertFalse(TailnetUrl.login(it)) }
    }
    @Test fun endpointIsAnHttpsMcpAddress() {
        assertTrue(TailnetUrl.endpoint("https://coredoit-use.tail123.ts.net/mcp"))
        assertFalse(TailnetUrl.endpoint("https://coredoit-use.tail123.ts.net/mcp?secret"))
        assertFalse(TailnetUrl.endpoint("https://coredoit-use.tail123.ts.net.fake.org/mcp"))
    }
}
