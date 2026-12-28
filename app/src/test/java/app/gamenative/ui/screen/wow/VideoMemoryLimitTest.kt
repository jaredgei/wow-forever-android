package app.gamenative.ui.screen.wow

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoMemoryLimitTest {
    private fun limit(gib: Double) = videoMemoryLimitMb((gib * (1L shl 30)).toLong())

    @Test
    fun `phones with 8 GB or less get a limit`() {
        assertEquals(2048, limit(5.4))
        assertEquals(2048, limit(7.3))
        assertEquals(2048, limit(8.0))
    }

    @Test
    fun `phones with more memory have none`() {
        assertEquals(0, limit(10.9))
        assertEquals(0, limit(15.0))
    }

    @Test
    fun `an unknown size has none`() = assertEquals(0, videoMemoryLimitMb(0))
}
