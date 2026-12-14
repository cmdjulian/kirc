# Integration test registries

`registries.sh` starts the registries of kirc's integration tests with `docker compose` (`compose.yaml`) and writes
their endpoints to `<state-dir>/endpoints.properties`. Gradle's `test` and `nativeTest` run it right before they
execute (not when up to date or from the build cache) and `:kirc:stopRegistries` afterwards, so the same tests run on
the JVM and as native image (no Testcontainers). `:kirc:startRegistries` starts them by hand.

| Key                   | Registry                   | Auth                                     |
|-----------------------|----------------------------|------------------------------------------|
| `registry2.anonymous` | `registry:2`               | none                                     |
| `registry2.basic`     | `registry:2`               | htpasswd (Basic)                         |
| `registry2.token`     | `registry:2`               | token (`cesanta/docker_auth`, `auth`)    |
| `registry3.anonymous` | `registry:3`               | none                                     |
| `registry3.basic`     | `registry:3`               | htpasswd (Basic)                         |
| `registry3.token`     | `registry:3`               | token (`cesanta/docker_auth`, `auth3`)   |
| `zot.anonymous`       | zot v2 (minimal)           | none                                     |
| `zot.basic`           | zot v2 (minimal)           | htpasswd (Basic) with access control     |
| `zot.token`           | zot v2 (minimal)           | token (`cesanta/docker_auth`)            |

The exact versions are pinned by digest in `compose.yaml` (kept up to date by Renovate); it is the source of truth.

Users (test-only credentials, bcrypt hashes in `htpasswd` and `auth_config.yml`):

| User     | Password        | Permissions                                                        |
|----------|-----------------|--------------------------------------------------------------------|
| `kirc`   | `kirc-secret`   | everything                                                         |
| `reader` | `reader-secret` | pull (zot and token registries; htpasswd of `registry:2`/`3` has no ACLs) |
| anonymous|                 | token registries: pull of `public/*` only                          |

Notes:

- All ports are published on random loopback ports. The token services start first, because their ports are part of
  the realms (`KIRC_IT_REALM`, `KIRC_IT_REALM3`) the registries announce. The signing certificate (RSA, self-signed)
  is generated with `openssl` per state directory; both token services sign with it.
- Two token services, because the registries find the signing key differently: `registry:2` and zot by the libtrust
  key ID that `docker_auth` writes into the token's `kid` by default (`auth`); `registry:3` (distribution v3) only by
  the key's RFC 7638 JWK thumbprint (or an `x5c` chain), so `auth3` runs the same configuration with
  `token.disable_legacy_key_id: true` (`registries.sh` writes it to `<state-dir>/auth3_config.yml`, needs
  `docker_auth` 1.14+). The registry never calls the token service, it only checks the signature against
  `rootcertbundle`.
- zot needs `"compat": ["docker2s2"]` to accept Docker schema 2 manifests, and asks for `repository::pull` to list its
  catalog with token auth. It mounts blobs across repositories only with `"dedupe": true` (otherwise it answers every
  mount with 202 and an upload session).
- If Docker is missing or the registries cannot be started (e.g. images cannot be pulled offline), `registries.sh up`
  stops what it started, writes `unavailable=<reason>` and the integration tests are skipped with that reason; with
  `KIRC_IT_REQUIRED=true` (CI) it fails instead. `-Pkirc.integration=false` neither starts the registries nor tells the
  tests where they are, so they are skipped.

Manual use:

```shell
integration/registries.sh up /tmp/kirc-it     # prints nothing but the ready line, see /tmp/kirc-it/endpoints.properties
integration/registries.sh down /tmp/kirc-it
```
