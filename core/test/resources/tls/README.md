# Test TLS material

`wrong-host.p12` is a self-signed certificate whose only subject alternative name is `dns:wrong.invalid`,
so a client that reaches it on `127.0.0.1` must refuse it on the hostname even when it trusts it.
`ZioHttpClientSuite` serves it from a loopback `HttpsServer` and also uses it as the trust store. Not a
secret: the password is `changeit`. Regenerate with:

```sh
keytool -genkeypair -alias wrong-host -keyalg EC -groupname secp256r1 -validity 36500 \
  -dname "CN=wrong.invalid" -ext "SAN=dns:wrong.invalid" -storetype PKCS12 \
  -keystore core/test/resources/tls/wrong-host.p12 -storepass changeit -keypass changeit
```

`loopback.p12` is the control: the same, but naming `ip:127.0.0.1`, so a client trusting it reaches the
loopback server. Same password:

```sh
keytool -genkeypair -alias loopback -keyalg EC -groupname secp256r1 -validity 36500 \
  -dname "CN=127.0.0.1" -ext "SAN=ip:127.0.0.1" -storetype PKCS12 \
  -keystore core/test/resources/tls/loopback.p12 -storepass changeit -keypass changeit
```
