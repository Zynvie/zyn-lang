# HTTP

`std.http` fetches pages and talks to web APIs, and runs web servers. It speaks HTTP/1.1, and HTTPS for fetching, on every backend: native programs carry their own TLS (from [Mbed TLS](https://github.com/Mbed-TLS/mbedtls)), so they need nothing installed on the computer they run on.

## Fetching

`httpGet` gets a URL. It gives a `Result`: `Ok` with the server's response, or `Err` with why there was none.

```zyn check
import std.http.{httpGet}

match httpGet("https://example.com") {
    Ok(page) -> println("{page.status}: {page.body.length} characters")
    Err(problem) -> println("Couldn't get it: {problem}")
}
```

A response is `Ok` whatever its status, a 404 too, since the server did answer: check `status`, or `isSuccess()` for any status from 200 to 299. `header(name)` reads a header, whatever its case. `Err` is for when there's no answer at all, with a message such as `Can't find the address of exampel.com`, `Can't connect to localhost:8080: connection refused`, or `The certificate of example.com isn't trusted: it has expired`.

`httpPost` sends a body, and `httpRequest` sends any method:

```zyn check
import std.http.*
import std.time.{seconds}

let headers = mutableMapOf<String, String>()
headers["Authorization"] = "Bearer my-token"

let created = httpPost("https://api.example.com/notes", "\{\"text\": \"hello\"}", contentType = "application/json", headers = headers)
let removed = httpRequest("DELETE", "https://api.example.com/notes/7", headers = headers, timeout = 5.seconds())
```

Bodies are text, sent and read as UTF-8. Redirects are followed (up to 10); `httpRequest(..., followRedirects = false)` gives the redirect itself instead. A request gives up after `timeout`, 30 seconds unless you say otherwise.

To put text into a URL, `urlEncode` makes it safe, and `urlDecode` reads it back:

```zyn
import std.http.{urlEncode, urlDecode}

let query = urlEncode("fish & chips")
println("https://example.com/search?q={query}")
println(urlDecode(query))
```

HTTPS checks the server's certificate against the ones the system trusts: the certificate store on Windows, and the usual CA bundle on Linux, macOS and the BSDs. Set `SSL_CERT_FILE` to a file of certificates to trust those instead, for a company's own authority or a test server. Requests go through the proxy that `HTTPS_PROXY` or `HTTP_PROXY` names, except for the hosts in `NO_PROXY` and this computer's own.

## Serving

`startServer` starts a server that answers each request with what a handler returns. It runs alongside the rest of the program, and `stop()` stops it:

```zyn
import std.http.*

let server = startServer(0, { request ->
    if request.path == "/hello" {
        textResponse("Hello, {request.query["name"] ?? "stranger"}!")
    } else {
        textResponse("There's nothing at {request.path}", 404)
    }
}).unwrap()

println(httpGet("{server.url()}/hello?name=Ada").unwrap().body)
println(httpGet("{server.url()}/nope").unwrap().status)
server.stop()
```

Port 0 picks a free port, and `server.port` says which; a real server names its port, like `startServer(8080, ...)`. The handler gets an `HttpRequest`, with the `method`, the `path`, the `query` values (already decoded), the `headers` and the `body`. It returns an `HttpResponse`: `textResponse`, `htmlResponse` and `jsonResponse` make the usual ones, and `withHeader` adds a header:

```zyn check
import std.http.*

let redirect = HttpResponse(302, "", [HttpHeader("Location", "/new-place")])
let page = htmlResponse("<h1>Welcome</h1>").withHeader("Cache-Control", "no-store")
let missing = jsonResponse("\{\"error\": \"not found\"}", 404)
```

For a program that is only a server, `serve` starts one and runs until the program is stopped:

```zyn check
import std.http.*

fn main() {
    let result = serve(8080, { request -> textResponse("You asked for {request.path}") })
    // serve only returns if the server couldn't start
    println(result)
}
```

A server listens on `127.0.0.1` unless told otherwise, so only programs on the same computer can reach it. Pass `host = "0.0.0.0"` to let other computers in.

Each request is answered in a [task](concurrent.md) of its own, so a slow request doesn't hold up the others, and the handler can run in several tasks at once: guard data that handlers change with a `Lock`, or use an `AtomicInt`. If the handler fails, the client gets a 500 and the error is shown on the error output; the server keeps going.

```zyn
import std.http.*
import std.concurrent.{AtomicInt}

let visits = AtomicInt()
let server = startServer(0, { _ -> textResponse("Visit number {visits.incrementAndGet()}") }).unwrap()
repeat(3) {
    println(httpGet(server.url()).unwrap().body)
}
server.stop()
```
