# Encoding and hashing

Two `std` modules work with [bytes](types.md): `std.encoding` writes them as text and reads them back, and `std.crypto` hashes them and makes random bytes that are safe for secrets.

## Base64 and hex

`encodeBase64` writes bytes as Base64 text. With `urlSafe = true`, `-` and `_` stand in for `+` and `/`, so the text fits in a URL or a file name; with `padding = false`, the `=` at the end are left out. `encodeHex` writes two hex digits for each byte, in lower case unless `upperCase = true`:

```zyn
import std.encoding.{encodeBase64, encodeHex}

let bytes = "ok?>".toBytes()
println(encodeBase64(bytes))
println(encodeBase64(bytes, urlSafe = true, padding = false))
println(encodeHex(bytesOf(1, 171, 255)))
println(encodeHex(bytesOf(1, 171, 255), upperCase = true))
```

`decodeBase64` and `decodeHex` read the text back into `Bytes`. They give a `Result`, an `Err` that says what's wrong with text that isn't Base64 or hex. `decodeBase64` reads both alphabets, with or without the `=`, and skips spaces and line breaks:

```zyn
import std.encoding.{decodeBase64, decodeHex}

println(decodeBase64("WnluPyBZZXMh").unwrap().decodeToString())
println(decodeHex("01abff").unwrap().toList())
println(decodeHex("xyz"))
```

## Hashes

`sha256` gives the SHA-256 hash of some bytes: 32 bytes, usually shown in hex. `sha1` gives SHA-1's 20 bytes, for formats that ask for it (Git object names, WebSocket handshakes); for anything about security, use SHA-256:

```zyn
import std.crypto.{sha256, sha1}
import std.encoding.{encodeHex}

println(encodeHex(sha256("abc".toBytes())))
println(encodeHex(sha1("abc".toBytes())))
```

## Signing messages

`hmacSha256(key, message)` gives 32 bytes that only someone with the key can make: send them with a message, and whoever has the key can check that it came from you and wasn't changed. Compare two of them with `constantTimeEquals`, which takes as long however many bytes match, so the time doesn't give away how much of a guess was right. `hmacSha1` is there for formats that need it, like TOTP codes:

```zyn
import std.crypto.{hmacSha256, constantTimeEquals}
import std.encoding.{encodeHex}

let key = "server secret".toBytes()
let message = "user=ada&role=admin".toBytes()
let signature = hmacSha256(key, message)
println(encodeHex(signature))

let received = hmacSha256(key, "user=ada&role=admin".toBytes())
println(constantTimeEquals(signature, received))
println(constantTimeEquals(signature, hmacSha256(key, "user=ada&role=root".toBytes())))
```

## Random bytes for secrets

`secureRandomBytes(count)` gives random bytes from the system's secure generator, for keys, tokens and salts. Unlike [std.random](random.md)'s numbers, they can't be guessed from earlier ones. `randomUuid()` in `std.random` uses the same generator:

```zyn no-output
import std.crypto.{secureRandomBytes}
import std.encoding.{encodeBase64}
import std.random.{randomUuid}

let token = encodeBase64(secureRandomBytes(32), urlSafe = true, padding = false)
println(token)
println(randomUuid())
```
