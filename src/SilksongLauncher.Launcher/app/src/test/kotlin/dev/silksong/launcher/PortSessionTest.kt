package dev.silksong.launcher

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PortSessionTest {
    @Test fun replacingSetupDuringDownloadKeepsTheSamePortAndItsLatestProgress() = runBlocking {
        val session = PortSession(null, gog = true)
        val first = async(start = CoroutineStart.UNDISPATCHED) { session.observe {} }
        val notification = mutableListOf<PortProgress>()
        val service = async(start = CoroutineStart.UNDISPATCHED) { session.observe { notification += it } }
        first.cancelAndJoin()

        val download = PortProgress(1, 3, "Downloading the game from GOG", fraction = 0.45f)
        session.report(download)
        yield()
        val reopened = mutableListOf<PortProgress>()
        val screen = async(start = CoroutineStart.UNDISPATCHED) { session.observe { reopened += it } }
        assertEquals(listOf(download), reopened)
        assertEquals(download, notification.last())

        val build = PortProgress(3, 3, "Building Silksong", "Compiling")
        session.report(build)
        yield()
        assertEquals(build, reopened.last())
        assertEquals(build, notification.last())
        val result = PortResult("The game is ready.", success = true)
        session.report(result)
        assertSame(result, service.await())
        assertSame(result, screen.await())
    }

    @Test fun aFailureDuringRecreationIsStillDelivered() = runBlocking {
        val session = PortSession(null, gog = true)
        val failed = PortResult("Sign in again", gogExpired = true)
        session.report(failed)
        assertSame(failed, session.observe { fail("No longer running") })
    }

    @Test fun progressHandlesUnknownLengthsAndBoundsBothDisplays() {
        val step = PortProgress(1, 3, "Downloading", "Downloading", note = "Connecting")
        assertTrue(step.indeterminate)
        assertEquals("Connecting", step.detail)
        assertTrue(step.copy(fraction = Float.NaN).indeterminate)
        val early = step.copy(fraction = 0.025f)
        assertFalse(early.indeterminate)
        assertEquals(25, early.units)
        assertEquals(String.format("%.1f%%", 2.5f), early.percent)
        val done = step.copy(fraction = 1.01f, note = "")
        assertEquals(1000, done.units)
        assertEquals("100%", done.detail)
    }
}
