package de.cmdjulian.kirc.docker

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * A fake `docker-credential-<name>` shell script in [dir] (put [dir] on the helper search path), implementing the
 * credential helper protocol with stored credentials in `[dir]/store`, plus special server URLs:
 *
 * - `found.example` and `https://index.docker.io/v1/`: user `helper-user`, secret `helper:secret`
 * - `token.example`: user `<token>`, secret `identity-secret`
 * - `empty.example`: empty user and secret
 * - `nouser.example`: empty user, secret `only-secret`
 * - `stderr-notfound.example`: "credentials not found in native keychain" on stderr, exit status 1
 * - `error.example`: "keychain locked" on stderr, exit status 2
 * - `noisy.example`: 1 MiB on stderr, exit status 3
 * - `garbage.example`: invalid JSON containing a secret
 * - `slow.example`: sleeps 60 seconds
 * - `huge.example`: 6 MB of output
 * - everything else: stored credentials or "credentials not found in native keychain", exit status 1
 *
 * `store` for `fail.example` fails with "read-only keychain" on stderr, exit status 6. `list` answers the content of
 * `[dir]/list.json` instead of the stored credentials if that file exists ([listAnswer]).
 *
 * Every call is appended to `[dir]/calls.log` as `<action> <stdin>`.
 */
class FakeCredentialHelper(val dir: Path, val name: String = "kirctest") {
    val calls: List<String>
        get() = dir.resolve("calls.log").let { if (Files.exists(it)) Files.readAllLines(it) else emptyList() }

    /** Makes `list` answer [json] as is; `null` answers the stored credentials again. */
    fun listAnswer(json: String?) {
        val file = dir.resolve("list.json")
        if (json == null) Files.deleteIfExists(file) else Files.writeString(file, json)
    }

    init {
        Files.createDirectories(dir.resolve("store"))
        val script = dir.resolve("docker-credential-$name")
        Files.writeString(script, SCRIPT)
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
    }

    companion object {
        private val SCRIPT = """
            |#!/bin/sh
            |dir=${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)
            |action=${'$'}1
            |input=${'$'}(cat)
            |printf '%s %s\n' "${'$'}action" "${'$'}input" >> "${'$'}dir/calls.log"
            |key() { printf '%s' "${'$'}1" | tr '/:' '__'; }
            |not_found() { echo "credentials not found in native keychain"; exit 1; }
            |case "${'$'}action" in
            |  get)
            |    case "${'$'}input" in
            |      found.example|https://index.docker.io/v1/) printf '{"ServerURL":"%s","Username":"helper-user","Secret":"helper:secret"}\n' "${'$'}input" ;;
            |      token.example) printf '{"ServerURL":"%s","Username":"<token>","Secret":"identity-secret"}\n' "${'$'}input" ;;
            |      empty.example) printf '{"ServerURL":"%s","Username":"","Secret":""}\n' "${'$'}input" ;;
            |      nouser.example) printf '{"ServerURL":"%s","Username":"","Secret":"only-secret"}\n' "${'$'}input" ;;
            |      stderr-notfound.example) echo "credentials not found in native keychain" >&2; exit 1 ;;
            |      error.example) echo "keychain locked" >&2; exit 2 ;;
            |      noisy.example) head -c 1048576 /dev/zero | tr '\0' 'e' >&2; exit 3 ;;
            |      garbage.example) printf '{"Secret":"leaked-secret"' ; exit 0 ;;
            |      slow.example) sleep 60 ;;
            |      huge.example) head -c 6000000 /dev/zero | tr '\0' 'a' ;;
            |      *) [ -f "${'$'}dir/store/${'$'}(key "${'$'}input")" ] || not_found; cat "${'$'}dir/store/${'$'}(key "${'$'}input")" ;;
            |    esac ;;
            |  store)
            |    url=${'$'}(printf '%s' "${'$'}input" | sed -n 's/.*"ServerURL":"\([^"]*\)".*/\1/p')
            |    [ -n "${'$'}url" ] || { echo "no ServerURL in ${'$'}input" >&2; exit 4; }
            |    [ "${'$'}url" != fail.example ] || { echo "read-only keychain" >&2; exit 6; }
            |    printf '%s' "${'$'}input" > "${'$'}dir/store/${'$'}(key "${'$'}url")" ;;
            |  erase)
            |    [ -f "${'$'}dir/store/${'$'}(key "${'$'}input")" ] || not_found
            |    rm "${'$'}dir/store/${'$'}(key "${'$'}input")" ;;
            |  list)
            |    [ ! -f "${'$'}dir/list.json" ] || { cat "${'$'}dir/list.json"; exit 0; }
            |    printf '{'
            |    sep=''
            |    for f in "${'$'}dir"/store/*; do
            |      [ -f "${'$'}f" ] || continue
            |      url=${'$'}(sed -n 's/.*"ServerURL":"\([^"]*\)".*/\1/p' "${'$'}f")
            |      user=${'$'}(sed -n 's/.*"Username":"\([^"]*\)".*/\1/p' "${'$'}f")
            |      printf '%s"%s":"%s"' "${'$'}sep" "${'$'}url" "${'$'}user"
            |      sep=','
            |    done
            |    printf '}' ;;
            |  *) echo "unknown action ${'$'}action" >&2; exit 5 ;;
            |esac
            |
        """.trimMargin()
    }
}
