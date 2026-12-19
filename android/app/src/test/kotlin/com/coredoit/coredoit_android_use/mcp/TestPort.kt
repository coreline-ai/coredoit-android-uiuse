package com.coredoit.coredoit_android_use.mcp

import java.net.InetAddress
import java.net.ServerSocket

// Bind only loopback. Start the test server before sending any request.
internal fun testPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
