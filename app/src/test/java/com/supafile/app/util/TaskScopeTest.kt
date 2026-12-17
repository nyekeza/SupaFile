package com.supafile.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Tests task cancellation and progress handling. */
class TaskScopeTest {

    @Test
    fun cancelAllInvalidatesInFlightWorkCleanly() {
        val scope = AppExecutors.TaskScope()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completedFlag = AtomicInteger(0)

        val token = scope.launchIo(
            work = { cancelled ->
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                if (!cancelled.get()) completedFlag.incrementAndGet()
                "first"
            },
            onUiResult = {
                completedFlag.addAndGet(10)
            }
        )

        assertTrue(started.await(2, TimeUnit.SECONDS))
        scope.cancelAll()
        token.set(true)
        release.countDown()
        Thread.sleep(60)
        assertEquals(0, completedFlag.get())
    }
}

