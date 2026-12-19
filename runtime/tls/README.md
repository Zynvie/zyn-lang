# Mbed TLS for native HTTPS

This folder holds part of [Mbed TLS](https://github.com/Mbed-TLS/mbedtls) 3.6.8. Native programs that use `std.http`
are built with it, so they can fetch `https://` URLs without needing OpenSSL or another TLS library on the machine.
The `zyn` binary carries these files inside it (compiler/src/gen/tlsfiles.zyn), and `zyn build --native` compiles
them only for programs that use HTTP. Programs on the JVM use Java's own TLS instead.

- `include/mbedtls/mbedtls_config.h` is Zyn's own configuration, not the one from Mbed TLS: a TLS 1.2 and 1.3 client
  with ECDHE key exchange, AES-GCM and ChaCha20-Poly1305, and the certificates in use on the web (RSA, ECDSA, PSS).
- `include/threading_alt.h` lets Mbed TLS use the Zyn runtime's mutexes, since native programs run tasks in parallel.
- Everything else is copied from the release, without its comments, by `vendor.zyn`.

The code that uses it is runtime/zyn_tls.c. It finds the system's trusted certificates in the usual places (the
certificate store on Windows, the CA bundle on Linux, macOS and the BSDs), or in the file that `SSL_CERT_FILE` names.

## Updating

Download a release of Mbed TLS (the release archive, not a git checkout: only the archive has the generated PSA
files), check its sha256 against the one on the release page, unpack it, and run:

```
zyn run runtime/tls/vendor.zyn path/to/mbedtls-3.x.y
```

Change `VERSION` in vendor.zyn first. If the new release needs more of its C files, add them to `SOURCES` there.
Then rebuild the compiler (compiler/bootstrap/build.sh --update), so it carries the new files.

3.6.8 came from `mbedtls-3.6.8.tar.bz2`, with sha256
`bc54b818e87f49c0b3281dd85d24adaede0e63b4e822e3fbd49c005a38b9595b`.

## License

Mbed TLS is Copyright The Mbed TLS Contributors, and is licensed under the Apache License 2.0 or the GNU General
Public License 2.0 or later, at your choice (see LICENSE in this folder). Zyn uses it under the Apache License 2.0.
Each file says so at its top. The files differ from the release in that their comments were taken out, and
`mbedtls_config.h` and `threading_alt.h` were written for Zyn.

Native programs built with HTTPS contain Mbed TLS, so they carry its Apache 2.0 license: if you hand such a program
to others, include its license notice (the LICENSE file here) with it.
