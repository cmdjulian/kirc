# TLS test keystores

Self-signed EC certificates (valid for 100 years) used by the transport contract tests. Store and key password:
`changeit`, alias `server`.

- `server.p12`: `CN=localhost`, SAN `localhost`, `127.0.0.1`, `::1`
- `wrong-host.p12`: `CN=wrong.example`, SAN `wrong.example` only, to prove host name verification

Generated with:

```shell
keytool -genkeypair -alias server -keyalg EC -groupname secp256r1 -dname "CN=localhost" \
  -ext "SAN=dns:localhost,ip:127.0.0.1,ip:::1" -validity 36500 -storetype PKCS12 \
  -keystore server.p12 -storepass changeit -keypass changeit
keytool -genkeypair -alias server -keyalg EC -groupname secp256r1 -dname "CN=wrong.example" \
  -ext "SAN=dns:wrong.example" -validity 36500 -storetype PKCS12 \
  -keystore wrong-host.p12 -storepass changeit -keypass changeit
```
