package de.cmdjulian.kirc.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Path

class OciLayoutSourceTest {
    @Test
    fun `toString names the directory and the image name, if any`() {
        val directory = Path.of("layout")

        ImageSource.ociLayout(directory).toString() shouldBe "OciLayoutSource(layout)"
        ImageSource.ociLayout(directory, "app:1").toString() shouldBe "OciLayoutSource(layout, app:1)"
    }
}
