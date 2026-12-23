# HTTP

`std.http` fetches pages and talks to web APIs, and runs web servers. It speaks HTTP/1.1, HTTPS for fetching, and [WebSockets](#websockets) on both sides, on every backend: native programs carry their own TLS (from [Mbed TLS](https://github.com/Mbed-TLS/mbedtls)), so they need nothing installed on the computer they run on.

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
let removed = httpRequest("DELETE", "https://api.example.com/notes/7", headers = headers, timeout = 5.seconds)
```

Bodies are text, sent and read as UTF-8. For binary data, a response's `bytes` is its body as it came, and `httpRequest("POST", url, bytes = data)` sends `Bytes`. Redirects are followed (up to 10); `httpRequest(..., followRedirects = false)` gives the redirect itself instead. When a redirect leads to another server, the `Authorization` and `Cookie` headers aren't sent along. A request gives up after `timeout`, 30 seconds unless you say otherwise, for all of it together: a server that sends its answer very slowly doesn't make it take longer.

A name and password in the URL (`https://ada:secret@example.com`) are sent as an `Authorization` header, and never shown in an error message.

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

Port 0 picks a free port, and `server.port` says which; a real server names its port, like `startServer(8080, ...)`. The handler gets an `HttpRequest`, with the `method`, the `path`, the `query` values (already decoded), the `headers` and the `body`. It returns an `HttpResponse`: `textResponse`, `htmlResponse`, `jsonResponse`, `bytesResponse`, `fileResponse` and `redirectResponse` make the usual ones, and `withHeader` adds a header:

```zyn check
import std.http.*

let redirect = HttpResponse(302, "", [HttpHeader("Location", "/new-place")])
let page = htmlResponse("<h1>Welcome</h1>").withHeader("Cache-Control", "no-store")
let missing = jsonResponse("\{\"error\": \"not found\"}", 404)
let picture = fileResponse("photos/cat.jpg")
let moved = redirectResponse("/new-place", 301)
```

`request.json()` reads a JSON body, `request.form()` the fields of an HTML form, and `jsonResponse(stringify(value))` sends JSON back. `path` is already decoded, `target` is the path and query exactly as the client sent them. A request's `bytes` is its body as it came, for uploads that aren't text.

## Routing

A `Router` sends each request to the handler of the route that fits it, so the handler doesn't have to look at the path itself. A part of a pattern written `:name` matches any part of the path, and the request's `params` has it; a `*` at the end matches the rest of the path. `files` serves a folder's files:

```zyn
import std.http.*
import std.json.{stringify}

let router = Router()
    .get("/", { _ -> htmlResponse("<h1>Home</h1>") })
    .get("/users/:id", { request -> textResponse("User number {request.params["id"]}") })
    .post("/users", { request ->
        match request.json() {
            Ok(user) -> jsonResponse(stringify(user), 201)
            Err(problem) -> textResponse("That isn't JSON: {problem}", 400)
        }
    })
    .files("/static", "public")

let server = startServer(0, router.handler()).unwrap()
println(httpGet("{server.url()}/users/7").unwrap().body)
println(httpPost("{server.url()}/users", "[1, 2]").unwrap().status)
println(httpGet("{server.url()}/nowhere").unwrap().status)
println(httpRequest("DELETE", "{server.url()}/users/7").unwrap().status)
server.stop()
```

Routes are tried in the order they were added. A path that no route has gets 404 Not Found (`notFound` sets a handler for those), and one that has routes but not for the request's method gets 405 Method Not Allowed. A GET route answers HEAD requests too. With `files("/static", "public")`, `/static/css/site.css` gets the file `public/css/site.css`, with the `Content-Type` its extension calls for; a folder gets its `index.html`, and paths with `..` get 404, so nothing outside the folder is served.

## Typed bodies

Most APIs send and take JSON. A route with a type argument reads the request's body into that type first, using [automatic serialization](serialization.md), so the handler gets a value instead of text to pick apart. A body that doesn't fit (not JSON, a field missing, a field of the wrong type) gets 400 Bad Request saying what's wrong, and the handler isn't called. `toJsonResponse` makes a response with a value as its JSON body:

```zyn
import std.http.*

data NewUser(name: String, age: Int)
data User(id: Int, name: String, age: Int)

let users = mutableListOf<User>()
let router = Router()
    .get("/users", { _ -> users.toList().toJsonResponse() })
    .post<NewUser>("/users") { request, user ->
        let made = User(users.size + 1, user.name, user.age)
        users.add(made)
        made.toJsonResponse(201)
    }

let server = startServer(0, router.handler()).unwrap()
println(httpPostJson<User>("{server.url()}/users", NewUser("Ada", 36)))
println(httpPost("{server.url()}/users", "\{\"name\": \"Grace\"\}", "application/json").unwrap().body)
println(httpGetJson<List<User>>("{server.url()}/users"))
server.stop()
```

`post<T>`, `put<T>` and `patch<T>` take a typed body; the routes without a type argument work as before, side by side with these. `request.decode<T>()` reads a body the same way in any handler, and `response.decode<T>()` reads a response's.

On the client's side, `httpGetJson<T>(url)` gets a URL and reads the response's body into a `T`, and `httpPostJson<T>(url, body)`, `httpPutJson` and `httpPatchJson` send `body` as JSON too. Each gives `Err` if there was no response, if its status isn't 2xx (with the status and the start of the body), or if the body isn't a `T`. Like every encoder, they and `toJsonResponse` won't write a [Secret](serialization.md#secrets) unless told to with `revealSecrets = true`.

## WebSockets

A WebSocket is a connection that stays open, over which both sides send messages whenever they like: for chats, live scores, games, or anything else a page would have to ask for again and again. `Router.socket` takes them at a path, and gives the handler a `WebSocket` for each client:

```zyn
import std.http.*

let router = Router().socket("/chat", { socket ->
    socket.onMessage({ text -> socket.send("You said {text}") })
})
let server = startServer(0, router.handler()).unwrap()

let client = openSocket("ws://127.0.0.1:{server.port}/chat").unwrap()
client.send("hello")
println(client.receive())
client.close()
server.stop()
```

`openSocket` is the client's side. It takes a `ws://` URL, or `wss://` for an encrypted one, and gives a `Result`, as the server may not be there or may not take the connection. A web page connects to the same server with JavaScript's `new WebSocket(url)`.

Both sides have the same `WebSocket`, with two ways to get messages. `onMessage` sets a handler that runs for each one, in a [task](concurrent.md) of the socket's own: one message at a time, in the order they came. `receive()` waits for the next one instead, and gives null once the connection is closed (or after a `timeout`, if you give one), which reads well for a back-and-forth:

```zyn
import std.http.*
import std.time.{seconds}

let router = Router().socket("/greeter/:language", { socket ->
    let hello = if socket.request.params["language"] == "tr" { "Merhaba" } else { "Hello" }
    while true {
        let name = socket.receive() ?? break
        socket.send("{hello}, {name}!")
    }
    println("closed with {socket.closedWith}")
})
let server = startServer(0, router.handler()).unwrap()

let socket = openSocket("ws://127.0.0.1:{server.port}/greeter/tr").unwrap()
for name in ["Ada", "Grace"] {
    socket.send(name)
    println(socket.receive(timeout = 5.seconds))
}
socket.close(4000, "no more names")
server.stop()
```

| | |
| --- | --- |
| `send(text)`, `sendBytes(bytes)`, `sendJson(value)` | sends a message: false if the connection is closed |
| `receive()`, `receiveBytes()`, `receiveJson<T>()` | waits for the next message |
| `onMessage { text -> }`, `onBytes { bytes -> }`, `onJson<T> { value -> }` | runs for each message |
| `onClose { how -> }` | runs once when the connection has ended, whichever way |
| `close(code, reason)` | closes it: code 1000, for being done, unless you give another; 4000 to 4999 are for your own |
| `await()` | waits until it's closed |
| `isOpen`, `closedWith` | whether it's open, and the `code` and `reason` it ended with |
| `request` | the request that opened it, with its `params`, `query` and `headers` |

A handler that sets `onMessage` can simply return: the connection stays open until one of the sides closes it. A client's program goes on too, until its sockets with handlers are closed. An error in a handler closes the socket with code 1011, and the server keeps going.

`sendJson`, `onJson<T>` and `receiveJson<T>` turn values into JSON and back, using [automatic serialization](serialization.md). A message that isn't a `T` closes the connection, saying what's wrong with it:

```zyn
import std.http.*

data Move(piece: String, x: Int, y: Int)

let router = Router().socket("/game", { socket ->
    socket.onJson<Move> { move -> socket.sendJson(move.copy(x = move.x + 1)) }
})
let server = startServer(0, router.handler()).unwrap()

let socket = openSocket("ws://127.0.0.1:{server.port}/game").unwrap()
socket.sendJson(Move("queen", 3, 4))
println(socket.receiveJson<Move>())
socket.send("\{\"piece\": \"king\"\}")
println(socket.receive())
println(socket.closedWith?.reason)
server.stop()
```

### Sending to many

A `SocketGroup` holds sockets that get the same messages, like everyone in a chat room. A socket that closes leaves its groups by itself:

```zyn check
import std.http.*

let room = SocketGroup()

let router = Router()
    .files("/", "public")
    .socket("/chat/:name", { socket ->
        let name = socket.request.params["name"]
        room.add(socket)
        room.send("{name} is here", except = socket)
        socket.onMessage({ text -> room.send("{name}: {text}") })
        socket.onClose({ _ -> room.send("{name} left") })
    })

println(serve(8080, router.handler()))
```

### What's taken care of

- **Lost connections**: a socket that has been quiet for 30 seconds gets a ping, and counts as lost when nothing comes back within another 30, so a client that lost its network doesn't stay forever. It ends with code 1006. `send` waits while the other side is slow to take what it gets, for 10 seconds at most.
- **Other sites' pages**: browsers let any page connect to any server, with the visitor's cookies. So a page from another site than the server's gets 403 Forbidden, unless `origins` lists it: `socket("/live", handler, origins = ["https://example.com"])`, or `["*"]` for all. Pages from `localhost` can reach a server on `localhost` on any port.
- **Large messages**: one longer than 16 MB closes the connection with code 1009. `maxMessageSize`, in bytes, sets another limit, for `socket` and for `openSocket`.
- **Protocols**: with `protocols = ["chat.v2", "chat.v1"]`, best first, the two sides agree on one that both know, which the socket's `protocol` says.
- **Stopping**: `server.stop()`, and stopping `serve`'s program, closes the open sockets with code 1001.

A handler that isn't in a `Router` takes a socket by returning `socketResponse(request, { socket -> ... })`.

## Running a server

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

A request with a body larger than 64 MB is answered with 413 Content Too Large, without reading it. `maxBodySize = 1_000_000`, in bytes, sets another limit.

Each connection is answered in a [task](concurrent.md) of its own, and kept open for the client's next request (HTTP keep-alive) until it has been quiet for 5 seconds, so a slow request doesn't hold up the others, and the handler can run in several tasks at once: guard data that handlers change with a `Lock`, or use an `AtomicInt`. If the handler fails, the client gets a 500 and the error is shown on the error output; the server keeps going.

When `serve`'s program is asked to stop (Ctrl+C, or SIGTERM from `kill`, Docker or systemd), the server stops taking requests, answers the ones it has already taken (giving them up to 30 seconds), and then the program ends, after the program's own [`onShutdown`](files.md#shutting-down-cleanly) blocks. `server.stop()` does the same for a server from `startServer`.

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

## Testing handlers

A test doesn't need a server to check what a router answers. `testClient(router)` sends requests straight to it, the way a server would hand them over, but with no port and no network, so tests are fast and can run at the same time:

```zyn test
import std.http.*

let notes = mutableListOf("Buy milk")

let router = Router()
    .get("/notes/:n", { request ->
        let n = request.params["n"]?.toIntOrNull() ?? -1
        if n >= 0 && n < notes.size { textResponse(notes[n]) } else { textResponse("No such note", 404) }
    })
    .post("/notes", { request ->
        notes.add(request.body)
        textResponse("Note {notes.size - 1}", 201)
    })

test "notes can be added and read" {
    let client = testClient(router)
    assertEq(client.get("/notes/0").body, "Buy milk")
    assertEq(client.get("/notes/5").status, 404)
    assertEq(client.post("/notes", "Call Ada").status, 201)
    assertEq(client.get("/notes/1").body, "Call Ada")
}
```

The client has `get`, `head`, `delete`, `post`, `put` and `patch` (the last three take a body, and a `contentType` that is plain text unless you say otherwise), and `request(method, path, body)` for any other method. `postJson(path, value)`, `putJson` and `patchJson` send a value as JSON, for routes with [typed bodies](#typed-bodies). A path can have a query string (`/search?q=zyn&page=2`), which the request's `query` gets as a server would give it. `headers = ["Accept": "text/html"]` adds headers to one request, and `client.defaultHeaders["Authorization"] = "Bearer abc"` to every request after it.

`client.socket(path)` opens a [WebSocket](#websockets) to the router in the same way, and gives a `Result` like `openSocket`. It works with [`withClock`](testing.md#time-in-tests), so a test of something that's sent every minute takes no time:

```zyn test
import std.http.*
import std.concurrent.{every}
import std.time.{minutes, withClock}

let router = Router().socket("/news", { socket ->
    var number = 0
    let job = every(1.minutes) {
        number += 1
        socket.send("News {number}")
    }
    socket.onClose({ _ -> job.cancel() })
})

test "news come every minute" {
    withClock {
        let socket = testClient(router).socket("/news").unwrap()
        assertEq(socket.receive(), "News 1")
        assertEq(socket.receive(), "News 2")
        socket.close()
    }
}
```

Where a server would answer 500 when a handler fails, the test client lets the failure through, so the test fails and shows where. For a handler that isn't a router, `TestClient(handler)` makes a client for any `(HttpRequest) -> HttpResponse`.
