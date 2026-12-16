package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.SourceDestinationAuth
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class AuthOptionsTest {
    private class Command : CoreSuspendingCliktCommand(name = "test") {
        val auth by AuthOptions()
        val srcAuth by AuthOptions("src-")
        val destAuth by AuthOptions("dest-")

        override suspend fun run() = Unit
    }

    private val target = Registry("target.example")
    private val other = Registry("other.example")
    private val secret = Credentials.basic("me", "SECRET")

    private fun parse(dir: Path, vararg args: String): Command = runBlocking {
        val authfile = dir.resolve("config.json").also { Files.writeString(it, "{}") }
        Command().also { it.parse(listOf("--authfile", authfile.toString()) + args) }
    }

    @Test
    fun `explicit credentials are bound to the target registry`(@TempDir dir: Path) {
        val provider = parse(dir, "--creds", "me:SECRET").auth.resolveProvider(registry = target)

        provider.credentials(target) shouldBe secret
        provider.credentials(other) shouldBe Credentials.Anonymous
    }

    @Test
    fun `unprefixed credentials go to the destination only, sources on it share them`(@TempDir dir: Path) {
        val command = parse(dir, "--creds", "me:SECRET")
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        auth.destination(target).credentials(other) shouldBe Credentials.Anonymous
        auth.source(listOf(other, target), target).credentials(other) shouldBe Credentials.Anonymous
        auth.source(listOf(other, target), target).credentials(target) shouldBe secret
    }

    @Test
    fun `--dest-creds wins over --creds for the destination`(@TempDir dir: Path) {
        val command = parse(dir, "--creds", "me:SECRET", "--dest-creds", "ci:TOKEN")
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        auth.destination(target).credentials(target) shouldBe Credentials.basic("ci", "TOKEN")
    }

    @Test
    fun `--src-creds are bound to the single source registry`(@TempDir dir: Path) {
        val command = parse(dir, "--src-creds", "reader:READ")
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        val provider = auth.source(listOf(other), target)
        provider.credentials(other) shouldBe Credentials.basic("reader", "READ")
        provider.credentials(target) shouldBe Credentials.Anonymous
    }

    @Test
    fun `--src-creds for sources on several registries are refused`(@TempDir dir: Path) {
        val command = parse(dir, "--src-creds", "reader:READ")
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        shouldThrow<InvalidRequestException> { auth.source(listOf(other, target), target) }
    }

    @Test
    fun `--dest-authfile wins over --authfile for the destination`(@TempDir dir: Path) {
        val rw = authfile(dir, "rw.json", "writer:WRITE")
        val command = parse(dir, "--dest-authfile", rw.toString())
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        auth.destination(target).credentials(target) shouldBe Credentials.basic("writer", "WRITE")
    }

    @Test
    fun `--src-authfile applies to a source on the destination registry`(@TempDir dir: Path) {
        val src = authfile(dir, "src.json", "reader:READ")
        val command = parse(dir, "--src-authfile", src.toString())
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        auth.source(listOf(target), target).credentials(target) shouldBe Credentials.basic("reader", "READ")
    }

    @Test
    fun `without --src options a source on the destination registry shares the --dest-authfile credentials`(@TempDir dir: Path) {
        val rw = authfile(dir, "rw.json", "writer:WRITE")
        val command = parse(dir, "--dest-authfile", rw.toString())
        val auth = SourceDestinationAuth(command.auth.settings(), command.srcAuth.settings(), command.destAuth.settings())

        auth.source(listOf(target), target).credentials(target) shouldBe Credentials.basic("writer", "WRITE")
    }

    /** An auth file [name] in [dir] holding [userAndPassword] for [target]. */
    private fun authfile(dir: Path, name: String, userAndPassword: String): Path {
        val encoded = Base64.getEncoder().encodeToString(userAndPassword.encodeToByteArray())
        return dir.resolve(name).also { Files.writeString(it, """{"auths":{"$target":{"auth":"$encoded"}}}""") }
    }
}
