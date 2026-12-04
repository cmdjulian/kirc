# Integration test registries

`registries.sh` starts the registries of kirc's integration tests with `docker compose` (`compose.yaml`) and writes
their endpoints to `<state-dir>/endpoints.properties`. Gradle's `test` and `nativeTest` run it right before they
execute (not when up to date or from the build cache) and `:kirc:stopRegistries` afterwards, so the same tests run on
the JVM and as native image (no Testcontainers). `:kirc:startRegistries` starts them by hand.

| Key                   | Registry                   | Auth                                     |
|-----------------------|----------------------------|------------------------------------------|
| `registry2.anonymous` | `registry:2.8.3`           | none                                     |
| `registry2.basic`     | `registry:2.8.3`           | htpasswd (Basic)                         |
| `registry2.token`     | `registry:2.8.3`           | token (`cesanta/docker_auth`, `auth`)    |
| `registry3.anonymous` | `registry:3.1.2`           | none                                     |
| `zot.anonymous`       | zot v2.1.23 (minimal)      | none                                     |
| `zot.basic`           | zot v2.1.23 (minimal)      | htpasswd (Basic) with access control     |
| `zot.token`           | zot v2.1.23 (minimal)      | token (`cesanta/docker_auth`)            |

Users (test-only credentials, bcrypt hashes in `htpasswd` and `auth_config.yml`):

| User     | Password        | Permissions                                                        |
|----------|-----------------|--------------------------------------------------------------------|
| `kirc`   | `kirc-secret`   | everything                                                         |
| `reader` | `reader-secret` | pull (zot and token registries; `registry:2` htpasswd has no ACLs) |
| anonymous|                 | token registries: pull of `public/*` only                          |

Notes:

- All ports are published on random loopback ports. The token service starts first, because its port is part of the
  realm (`KIRC_IT_REALM`) the registries announce. Its signing certificate is generated with `openssl` per run.
- `registry:3` cannot verify `docker_auth` tokens (distribution v3 changed the key IDs), so it runs anonymously only.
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
