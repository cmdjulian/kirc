package de.cmdjulian.kirc.image

import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class OciLayoutSinkLockLeakTest {
    private fun lockCount(): Int {
        val field = OciLayoutSink::class.java.getDeclaredField("locks")
        field.isAccessible = true
        return (field.get(null) as ConcurrentHashMap<*, *>).size
    }

    @Test
    fun `sinks for discarded directories do not leave lock entries behind`() {
        val before = lockCount()
        repeat(100) {
            val directory = Files.createTempDirectory("job")
            // a pull that fails before writing anything (e.g. NotFoundException) still constructs the sink
            ImageSink.ociLayout(directory)
            Files.delete(directory)
        }
        // every sink is unreachable and its directory gone, so the static lock map must not grow by one entry per job
        (lockCount() - before) shouldBeLessThanOrEqual 0
    }
}
