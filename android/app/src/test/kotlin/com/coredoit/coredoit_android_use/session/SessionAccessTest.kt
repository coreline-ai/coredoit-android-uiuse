package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class SessionAccessTest {
    private val listed = mutableSetOf("a")
    private val access = SessionAccess({ it in listed }, { "a".takeIf { _ -> it == "mac" } })
    private val view = Any()

    private fun connect(peer: String?, client: String? = null) {
        access.hold(SessionAccess.Recipient(view, "token-$peer", peer, client))
    }
    private fun works(peer: String?, view: Any? = this.view, running: Boolean = true) =
        access.accepts("Bearer token-$peer", view, running)

    @Test fun onlyTheCurrentComputerOnTheSameLiveConnectionIsAccepted() {
        assertFalse(works("mac"))
        connect("mac")
        assertTrue(works("mac"))
        assertFalse(access.accepts(null, view, true))
        assertFalse(access.accepts("token-mac", view, true))
        assertFalse(works("other"))
        assertFalse(works("mac", view = Any()))
        assertFalse(works("mac", view = null))
        assertFalse(works("mac", running = false))
        connect("other")
        assertFalse(works("mac"))
    }

    @Test fun aRemovedRegistrationEndsTheConnectionItHolds() {
        // Whether it came with its key or with a number.
        for (client in listOf("a", null)) {
            listed += "a"
            connect("mac", client)
            assertTrue(works("mac") && access.heldBy("a") && !access.heldBy("b"))
            listed.clear()
            assertFalse(works("mac"))
        }
        // A computer without any registration depends on its number alone.
        connect("guest")
        assertTrue(works("guest"))
        assertFalse(access.heldBy("a"))
        // One that did not say who it is may be the removed one.
        connect(null)
        assertTrue(works(null) && access.heldBy("a"))
        access.wireless = null
        assertFalse(access.heldBy("a"))
    }

    @Test fun anMcpSessionBelongsToTheTokenThatOpenedItOncePublished() {
        var token: Any? = null
        assertNull(access.owner { error("not asked") })
        val before = access.owner { token }
        access.published = true
        val first = Any().also { token = it }
        val opened = access.owner { token }
        assertSame(first, opened)
        token = Any()
        assertNotSame(opened, access.owner { token })
        // An MCP session from before the address was public is not the service's either.
        assertNotSame(before, access.owner { token })
    }

    @Test fun aRememberedComputerWaitsForTheOwnerWhileAnotherOneIsConnected() {
        assertTrue(access.free("mac"))
        connect("mac", "a")
        assertTrue(access.free("mac"))
        assertFalse(access.free("other"))
        // A connection from an unknown computer is somebody's too.
        connect(null)
        assertFalse(access.free("mac"))
    }

    @Test fun onceControlWasPublishedItBelongsToTheApprovedServiceUntilTheSessionEnds() {
        assertTrue(access.mayControl(true) { error("not asked") })
        assertFalse(access.mayControl(false) { true })
        connect("mac", "a")
        access.published = true
        assertTrue(access.mayControl(true) { true })
        // The address closed, or the token lacks control: nothing falls back to the owner's own control.
        assertFalse(access.mayControl(true) { false })
        assertFalse(access.mayControl(false) { true })
        assertFalse(works("mac"))
        assertFalse(access.free("mac"))
    }

    private var made = 0
    private fun join(key: String, client: String? = null, prepare: () -> Unit = {}) =
        access.join(key, client, "Mac", { "link-${++made}" }, prepare)

    @Test fun aLinkedComputerComesBackToTheSameGrant() {
        var prepared = 0
        val first = join("mac", "a") { prepared++ }!!
        assertSame(first, join("mac", "a") { prepared++ })
        assertEquals(1, prepared)
        assertTrue(access.acceptsLink("mac", "Bearer link-1"))
        assertFalse(access.acceptsLink("mac", "Bearer link-2"))
        assertFalse(access.acceptsLink("mac", null))
        assertFalse(access.acceptsLink("other", "Bearer link-1"))
        // Tailscale has no say in it: neither its state nor whether it runs.
        assertTrue(access.ownersAlone(null, false) && access.ownersAlone(Any(), true))
        // The grant is worth nothing without the connection that proved the key.
        assertFalse(access.accepts("Bearer link-1", null, true))
        assertFalse(access.accepts("Bearer link-1", view, true))
    }

    @Test fun oneComputerAtATimeWhicheverWayItCame() {
        // Saying hello takes nothing away from the owner's other computer. Using the session does.
        var prepared = 0
        assertNotNull(join("mac", "a") { prepared++ })
        assertNotNull(join("other") { prepared++ })
        assertFalse(access.acceptsLink("mac", "Bearer link-1"))
        assertFalse(access.acceptsLink("other", "Bearer link-1"))
        assertNotNull(join("mac", "a") { prepared++ })
        assertEquals(3, prepared)
        assertTrue(access.acceptsLink("mac", "Bearer link-3"))
        assertNull(join("other"))
        assertTrue(access.acceptsLink("mac", "Bearer link-3"))
        access.wireless = null
        connect("mac", "a")
        assertNull(join("mac", "a"))
        assertFalse(access.acceptsLink("mac", "Bearer token-mac"))
        assertFalse(access.ownersAlone(Any(), true))
        assertTrue(access.ownersAlone(view, true))
        access.wireless = null
        access.published = true
        assertNull(join("mac", "a"))
    }

    @Test fun removingALinkedComputerEndsItsGrantAndAGuestHasNoneToRemove() {
        join("mac", "a")
        assertTrue(access.heldBy("a") && !access.heldBy("b"))
        listed.clear()
        assertFalse(access.acceptsLink("mac", "Bearer link-1"))
        access.wireless = null
        join("guest")
        assertTrue(access.acceptsLink("guest", "Bearer link-2"))
        assertFalse(access.heldBy("a"))
        access.published = true
        assertFalse(access.acceptsLink("guest", "Bearer link-2"))
    }
}
