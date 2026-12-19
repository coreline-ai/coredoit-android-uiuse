package com.coredoit.coredoit_android_use.capture

import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.mcp.imageResponse
import io.modelcontextprotocol.kotlin.sdk.types.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PreviewDeliveryTest {
    @Test fun pollsDoNotRecaptureAndOutputIsMcpImageContent() {
        val delivery = PreviewDelivery { System.nanoTime() / 1_000_000 }
        val calls = AtomicInteger()
        val allow = CountDownLatch(1)
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        fun poll() = delivery.request("A", "owner") {
            calls.incrementAndGet()
            check(allow.await(2, TimeUnit.SECONDS))
            jpeg.copyOf()
        }
        assertNull(poll())
        assertNull(poll())
        assertEquals("image_busy", assertThrows(Refused::class.java) {
            delivery.request("B", "owner") { error("unexpected") }
        }.code)
        allow.countDown()
        val bytes = (1..200).firstNotNullOf { Thread.sleep(5); poll() }
        assertEquals(1, calls.get())
        val reply = imageResponse("A", bytes)
        val image = reply.content.last() as ImageContent
        assertEquals("image/jpeg", image.mimeType)
        assertArrayEquals(jpeg, java.util.Base64.getDecoder().decode(image.data))
        assertTrue((reply.content.first() as TextContent).text.contains("frameId"))
        assertThrows(Refused::class.java) { imageResponse("A", ByteArray(1048577)) }
    }

    @Test fun ownerChangeAndExpiryCancelAnInFlightFrame() {
        for (owner in listOf("first", "second")) {
            var clock = 0L
            val slot = PreviewDelivery { clock }
            val latch = CountDownLatch(1)
            val finished = CountDownLatch(1)
            var valid = true
            slot.request("frame", "first") { active ->
                latch.await(2, TimeUnit.SECONDS)
                valid = active()
                finished.countDown()
                byteArrayOf(1)
            }
            if (owner == "first") clock = 70_000
            assertEquals("cancelled", assertThrows(Refused::class.java) {
                slot.request("frame", owner) { error("no recapture") }
            }.code)
            latch.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertFalse(valid)
        }
    }
}
