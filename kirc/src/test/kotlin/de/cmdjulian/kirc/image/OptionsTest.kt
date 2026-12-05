package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ArchiveSettings
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RepositoryRef
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test

class OptionsTest {
    private val listener = ProgressListener { }

    @Test
    fun `no options are the defaults`() {
        val pull = PullSettings.of(emptyArray())
        pull.platforms.mode shouldBe PlatformFilter.Mode.SINGLE
        pull.parallelism.shouldBeNull()
        pull.progress shouldBeSameInstanceAs ProgressListener.NONE

        val push = PushSettings.of(emptyArray())
        push.platforms shouldBeSameInstanceAs PlatformFilter.all()
        push.layerCompression shouldBe Compression.GZIP
        push.mountFrom.shouldBeNull()

        val copy = CopySettings.of(emptyArray())
        copy.platforms shouldBeSameInstanceAs PlatformFilter.all()
        copy.referrers.shouldBeFalse()
        copy.mount.shouldBeTrue()
        copy.destination.shouldBeNull()

        val export = ExportSettings.of(emptyArray())
        export.format shouldBe ArchiveFormat.DOCKER_25
        export.compression shouldBe Compression.NONE
        export.platforms.mode shouldBe PlatformFilter.Mode.SINGLE

        val archive = ArchiveSettings.of(emptyArray())
        archive.verifyDiffIds.shouldBeTrue()
        archive.maxEntries shouldBe 100_000
        archive.maxMetadata shouldBe (64L shl 20)
        archive.maxZstdWindow shouldBe (128L shl 20)
    }

    @Test
    fun `every option sets its setting`() {
        val arm64 = PlatformFilter.single(Platform.LINUX_ARM64)
        val pull = PullSettings.of(arrayOf<PullOption>(arm64, TransferOption.parallelism(7), TransferOption.progress(listener)))
        pull.platforms shouldBeSameInstanceAs arm64
        pull.parallelism shouldBe 7
        pull.progress shouldBeSameInstanceAs listener

        val repository = RepositoryRef.parse("registry.example/team/base")
        val push =
            PushSettings.of(
                arrayOf(
                    Compression.ZSTD,
                    PushOption.mountFrom(RepositoryRef.parse("registry.example/team/base")),
                    TransferOption.parallelism(2),
                ),
            )
        push.layerCompression shouldBe Compression.ZSTD
        push.mountFrom shouldBe repository
        push.parallelism shouldBe 2

        RegistryClient.create().use { client ->
            val copy =
                CopySettings.of(
                    arrayOf(CopyOption.INCLUDE_REFERRERS, CopyOption.NO_MOUNT, CopyOption.destinationClient(client)),
                )
            copy.referrers.shouldBeTrue()
            copy.mount.shouldBeFalse()
            copy.destination shouldBeSameInstanceAs client
        }

        val export =
            ExportSettings.of(
                arrayOf(ArchiveFormat.LEGACY, Compression.GZIP, PlatformFilter.all(), TransferOption.progress(listener)),
            )
        export.format shouldBe ArchiveFormat.LEGACY
        export.compression shouldBe Compression.GZIP
        export.platforms shouldBeSameInstanceAs PlatformFilter.all()
        export.progress shouldBeSameInstanceAs listener

        val archive = ArchiveSettings.of(
            arrayOf(
                ArchiveOption.NO_DIFF_ID_VERIFICATION,
                ArchiveOption.maxEntries(10),
                ArchiveOption.maxMetadata(2048),
                ArchiveOption.maxZstdWindow(4096),
            ),
        )
        archive.verifyDiffIds.shouldBeFalse()
        archive.maxEntries shouldBe 10
        archive.maxMetadata shouldBe 2048
        archive.maxZstdWindow shouldBe 4096
    }

    @Test
    fun `two options of a kind are rejected`() {
        shouldThrow<IllegalArgumentException> { PullSettings.of(arrayOf<PullOption>(PlatformFilter.all(), PlatformFilter.current())) }
            .message shouldContain "conflicting options PlatformFilter(all) and PlatformFilter(single"
        shouldThrow<IllegalArgumentException> { PushSettings.of(arrayOf<PushOption>(Compression.GZIP, Compression.ZSTD)) }
            .message shouldContain "conflicting options GZIP and ZSTD"
        shouldThrow<IllegalArgumentException> {
            CopySettings.of(arrayOf<CopyOption>(TransferOption.parallelism(1), TransferOption.parallelism(2)))
        }
            .message shouldContain "TransferOption.parallelism(1) and TransferOption.parallelism(2)"
        shouldThrow<IllegalArgumentException> {
            ExportSettings.of(arrayOf<ExportOption>(TransferOption.progress(listener), TransferOption.progress(listener)))
        }
        shouldThrow<IllegalArgumentException> { CopySettings.of(arrayOf(CopyOption.NO_MOUNT, CopyOption.NO_MOUNT)) }
            .message shouldContain "CopyOption.NO_MOUNT"
        shouldThrow<IllegalArgumentException> {
            ArchiveSettings.of(arrayOf(ArchiveOption.maxEntries(1), ArchiveOption.maxEntries(2)))
        }
    }

    @Test
    fun `different kinds of one marker combine`() {
        // flags are kinds of their own, a Compression and an ArchiveFormat are different kinds
        CopySettings.of(arrayOf(CopyOption.NO_MOUNT, CopyOption.INCLUDE_REFERRERS)).referrers.shouldBeTrue()
        ExportSettings.of(arrayOf<ExportOption>(Compression.ZSTD, ArchiveFormat.OCI)).format shouldBe ArchiveFormat.OCI
    }

    @Test
    fun `invalid values are rejected by the factories`() {
        shouldThrow<IllegalArgumentException> { TransferOption.parallelism(0) }
        shouldThrow<IllegalArgumentException> { ArchiveOption.maxEntries(0) }
        shouldThrow<IllegalArgumentException> { ArchiveOption.maxMetadata(0) }
        shouldThrow<IllegalArgumentException> { ArchiveOption.maxZstdWindow(1023) }
    }
}
