package app.kinclude

import app.kinclude.ui.loadKeepingLast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class ScreenRefreshTest {
    @Test fun changesFromManyThreadsAreEachCounted() {
        val tick = MutableStateFlow(0L)
        val start = CountDownLatch(1)
        val threads = (1..8).map { thread { start.await(); repeat(10_000) { tick.bump() } } }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(80_000L, tick.value)
    }

    @Test fun aLoadThatFailsOnceIsTriedAgain() = runBlocking {
        var calls = 0
        val got = loadKeepingLast("before", retryMs = 1) { if (++calls == 1) error("busy") else "after" }
        assertEquals("after", got)
        assertEquals(2, calls)
    }

    @Test fun aLoadThatKeepsFailingLeavesWhatWasShown() = runBlocking {
        var calls = 0
        assertEquals("before", loadKeepingLast("before", retryMs = 1) { calls++; error("busy") })
        assertEquals(2, calls)
        assertEquals(null, loadKeepingLast<String>(null, retryMs = 1) { error("busy") })
    }

    @Test fun aCancellationIsPassedOnNotRetried() = runBlocking {
        var calls = 0
        try { loadKeepingLast("before", retryMs = 1) { calls++; throw CancellationException("gone") }; fail("swallowed") }
        catch (_: CancellationException) {}
        assertEquals(1, calls)
    }
}
