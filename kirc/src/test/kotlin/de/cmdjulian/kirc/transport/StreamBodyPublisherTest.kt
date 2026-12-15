package de.cmdjulian.kirc.transport

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.util.concurrent.Flow
import kotlin.random.Random

class StreamBodyPublisherTest {
    @Test
    fun `the stream is sent in full chunks, then the stream is closed and the body completes`() {
        val data = Random(1).nextBytes(2 * StreamBodyPublisher.CHUNK_SIZE + 100)
        val input = Tracked(ByteArrayInputStream(data))
        val subscriber = Recorder()
        StreamBodyPublisher({ input }).subscribe(subscriber)
        subscriber.subscription.request(Long.MAX_VALUE)

        subscriber.sizes shouldContainExactly listOf(StreamBodyPublisher.CHUNK_SIZE, StreamBodyPublisher.CHUNK_SIZE, 100)
        subscriber.bytes.toByteArray() shouldBe data
        subscriber.completed shouldBe true
        subscriber.error.shouldBeNull()
        input.closed shouldBe true
    }

    @Test
    fun `chunks follow the demand`() {
        val input = Tracked(ByteArrayInputStream(ByteArray(10 * 4)))
        val subscriber = Recorder()
        StreamBodyPublisher({ input }, chunkSize = 4).subscribe(subscriber)

        subscriber.sizes shouldBe emptyList()
        subscriber.subscription.request(3)
        subscriber.sizes.size shouldBe 3
        subscriber.completed shouldBe false
        subscriber.subscription.request(Long.MAX_VALUE)
        // the demand saturates instead of overflowing
        subscriber.subscription.request(Long.MAX_VALUE)
        subscriber.sizes.size shouldBe 10
        // a full last chunk: the end is noticed by an empty read
        subscriber.completed shouldBe true
        input.closed shouldBe true
    }

    @Test
    fun `a source with nothing more available is sent as it arrives, not held back to fill the chunk`() {
        // like a download being copied: each read returns what arrived, available() is 0 until more arrives
        val source = object : InputStream() {
            var left = 3

            override fun read(): Int = throw UnsupportedOperationException()

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left == 0) return -1
                left--
                b.fill(7, off, off + 5)
                return 5
            }

            override fun available(): Int = 0
        }
        val subscriber = Recorder()
        StreamBodyPublisher({ source }).subscribe(subscriber)
        subscriber.subscription.request(Long.MAX_VALUE)

        subscriber.sizes shouldContainExactly listOf(5, 5, 5)
        subscriber.completed shouldBe true
    }

    @Test
    fun `bytes read before available fails are sent, the next read reports the failure`() {
        val source = object : InputStream() {
            var reads = 0

            override fun read(): Int = throw UnsupportedOperationException()

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (reads++ > 0) throw IOException("closed")
                b.fill(1, off, off + 3)
                return 3
            }

            override fun available(): Int = throw IOException("closed")
        }
        val subscriber = Recorder()
        StreamBodyPublisher({ source }).subscribe(subscriber)
        subscriber.subscription.request(Long.MAX_VALUE)

        subscriber.sizes shouldContainExactly listOf(3)
        subscriber.error.shouldBeInstanceOf<UncheckedIOException>().cause!!.message shouldBe "closed"
    }

    @Test
    fun `an empty stream completes without a chunk`() {
        val subscriber = Recorder()
        StreamBodyPublisher({ InputStream.nullInputStream() }).subscribe(subscriber)
        subscriber.subscription.request(1)

        subscriber.sizes shouldBe emptyList()
        subscriber.completed shouldBe true
    }

    @Test
    fun `requesting from onNext does not recurse`() {
        val chunks = 50_000
        val subscriber = object : Recorder() {
            override fun onNext(item: ByteBuffer) {
                super.onNext(item)
                subscription.request(1)
            }
        }
        StreamBodyPublisher({ ByteArrayInputStream(ByteArray(chunks)) }, chunkSize = 1).subscribe(subscriber)
        subscriber.subscription.request(1)

        subscriber.sizes.size shouldBe chunks
        subscriber.completed shouldBe true
    }

    @Test
    fun `a read error is signalled as UncheckedIOException and closes the stream`() {
        val input = Tracked(
            object : InputStream() {
                override fun read(): Int = throw IOException("disk gone")
            },
        )
        val subscriber = Recorder()
        StreamBodyPublisher({ input }).subscribe(subscriber)
        subscriber.subscription.request(1)

        val error = subscriber.error.shouldBeInstanceOf<UncheckedIOException>()
        error.cause!!.message shouldBe "disk gone"
        input.closed shouldBe true
        subscriber.completed shouldBe false
    }

    @Test
    fun `a runtime failure of a read is signalled as it is`() {
        val subscriber = Recorder()
        StreamBodyPublisher({
            object : InputStream() {
                override fun read(): Int = error("broken")
            }
        }).subscribe(subscriber)
        subscriber.subscription.request(1)

        subscriber.error.shouldBeInstanceOf<IllegalStateException>().message shouldBe "broken"
    }

    @Test
    fun `a failing close at the end is signalled instead of completion`() {
        val subscriber = Recorder()
        StreamBodyPublisher({
            object : FilterInputStream(ByteArrayInputStream(ByteArray(3))) {
                override fun close() = throw IOException("close failed")
            }
        }).subscribe(subscriber)
        subscriber.subscription.request(1)

        subscriber.sizes shouldContainExactly listOf(3)
        subscriber.completed shouldBe false
        subscriber.error.shouldBeInstanceOf<UncheckedIOException>().cause!!.message shouldBe "close failed"
    }

    @Test
    fun `a non-positive request is an error`() {
        val input = Tracked(ByteArrayInputStream(ByteArray(10)))
        val subscriber = Recorder()
        StreamBodyPublisher({ input }).subscribe(subscriber)
        subscriber.subscription.request(0)

        subscriber.error.shouldBeInstanceOf<IllegalArgumentException>()
        input.closed shouldBe true
        // nothing more after the error
        subscriber.subscription.request(1)
        subscriber.sizes shouldBe emptyList()
    }

    @Test
    fun `a cancelled subscription sends nothing more and leaves the stream open`() {
        val input = Tracked(ByteArrayInputStream(ByteArray(10 * 4)))
        val subscriber = Recorder()
        StreamBodyPublisher({ input }, chunkSize = 4).subscribe(subscriber)
        subscriber.subscription.request(2)
        subscriber.subscription.cancel()
        subscriber.subscription.request(5)

        subscriber.sizes.size shouldBe 2
        subscriber.completed shouldBe false
        input.closed shouldBe false
    }

    @Test
    fun `every subscription opens the stream again and an opener failure propagates`() {
        var opened = 0
        val publisher = StreamBodyPublisher({
            opened++
            ByteArrayInputStream(ByteArray(5))
        })
        repeat(2) {
            val subscriber = Recorder()
            publisher.subscribe(subscriber)
            subscriber.subscription.request(1)
            subscriber.completed shouldBe true
        }
        opened shouldBe 2

        shouldThrow<IllegalStateException> {
            StreamBodyPublisher({ throw IllegalStateException("cannot open") }).subscribe(Recorder())
        }.message shouldBe "cannot open"
        shouldThrow<IllegalArgumentException> { StreamBodyPublisher({ InputStream.nullInputStream() }, chunkSize = 0) }
    }

    private class Tracked(input: InputStream) : FilterInputStream(input) {
        var closed = false

        override fun close() {
            closed = true
            super.close()
        }
    }

    private open class Recorder : Flow.Subscriber<ByteBuffer> {
        lateinit var subscription: Flow.Subscription
        val sizes = ArrayList<Int>()
        val bytes = ByteArrayOutputStream()
        var completed = false
        var error: Throwable? = null

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
        }

        override fun onNext(item: ByteBuffer) {
            sizes += item.remaining()
            val array = ByteArray(item.remaining())
            item.get(array)
            bytes.write(array)
        }

        override fun onError(throwable: Throwable) {
            error = throwable
        }

        override fun onComplete() {
            completed = true
        }
    }
}
