# Files and programs

Three `std` modules cover what a program does outside itself: `std.fs` reads and writes files and folders, `std.process` runs other programs, and `std.system` gives the command line, the environment and the exit code. They work the same in every backend.

## Reading and writing files

`readFile` gives a file's text and `writeFile` replaces it. Paths are relative to the folder the program runs in. Each returns a `Result`, so a missing file or a folder you can't write to is an `Err` with the reason, not a crash:

```zyn
import std.fs.{readFile, writeFile}

writeFile("notes.txt", "milk\neggs\n").unwrap()
let text = readFile("notes.txt").unwrap()
println(text.lines())

match readFile("missing.txt") {
    Ok(t) -> println(t)
    Err(e) -> println("Can't read it: {e}")
}
```

Text is read and written as UTF-8. For other files, `readBytes` and `writeBytes` work with `Bytes`, exactly as they are on disk:

```zyn
import std.fs.{readBytes, writeBytes}

writeBytes("data.bin", bytesOf(0, 1, 254, 255)).unwrap()
let bytes = readBytes("data.bin").unwrap()
println(bytes.size)
println(bytes[3])
```

`appendFile` adds text at the end of a file, and makes the file if there's none:

```zyn
import std.fs.{appendFile, readFile}

appendFile("today.log", "started\n").unwrap()
appendFile("today.log", "stopped\n").unwrap()
print(readFile("today.log").unwrap())
```

`fileExists` and `isDirectory` answer with a `Bool`. `fileSize` gives a file's size in bytes, and `lastModified` when it last changed, as an `Instant` of [std.time](time.md):

```zyn
import std.fs.{fileExists, isDirectory, fileSize, lastModified, writeFile}
import std.time.{now, minutes}

writeFile("here.txt", "héllo").unwrap()
println(fileExists("here.txt"))
println(fileExists("gone.txt"))
println(isDirectory("."))
println(fileSize("here.txt"))
println(lastModified("here.txt").unwrap() > now() - 1.minutes)
```

## Resources

Files a program needs wherever it runs, like default settings, templates or images, go in a `resources/` folder: next to the program, or in a [project](projects.md)'s folder. `readResourceText` and `readResource` read them by their path in the folder:

```text
app.zyn
resources/
├── defaults.toml
└── images/logo.png
```

```zyn check
import std.fs.{readResource, readResourceText}

fn main() {
    let defaults = readResourceText("defaults.toml").unwrap()
    let logo = readResource("images/logo.png").unwrap()
    println("{defaults.length} characters of settings, a {logo.size}-byte logo")
}
```

They come with the program however it's built: `zyn run` reads them from the folder, [`zyn build`](jvm.md#resources) puts them in the jar, and [`zyn build --native`](native.md) builds them into the executable, so it can be copied anywhere on its own. In a project, `${version}` and the other [placeholders](projects.md#resources) in text files are filled in, the same way in each. A path that isn't there gives an `Err`.

## Folders

`makeDirectory` makes a folder, and the folders it's in if they're missing (it's fine if it's already there). `listFiles` gives the names in a folder, sorted. `copyFile` copies a file, `moveFile` moves or renames a file or folder, `deleteFile` deletes a file or an empty folder, and `deleteRecursively` deletes a folder with everything in it:

```zyn
import std.fs.{makeDirectory, writeFile, listFiles, copyFile, moveFile, deleteRecursively, fileExists}

makeDirectory("out/logs").unwrap()
writeFile("out/a.txt", "a").unwrap()
copyFile("out/a.txt", "out/b.txt").unwrap()
moveFile("out/b.txt", "out/logs/b.txt").unwrap()
println(listFiles("out").unwrap())
println(listFiles("out/logs").unwrap())
deleteRecursively("out").unwrap()
println(fileExists("out"))
```

`makeTempFolder` makes a new, empty folder among the system's temporary files and gives its path. It stays until something deletes it, so a [`defer`](functions.md#defer) right after it helps:

```zyn
import std.fs.{makeTempFolder, writeFile, readFile, deleteRecursively, joinPath}

fn main() {
    let folder = makeTempFolder().unwrap()
    defer { deleteRecursively(folder) }
    let file = joinPath(folder, "draft.txt")
    writeFile(file, "only for now").unwrap()
    println(readFile(file).unwrap())
}
```

## Finding files

`walkFiles` lists every file under a folder, in the folders inside it too, as paths relative to it, sorted. `glob` keeps the ones that match a pattern: `*` matches any characters but `/`, `**` any number of folders (or none), `?` one character, `[abc]` one of those characters and `{a,b}` either word (written `\{a,b\}` in a Zyn string, where `{` starts an interpolation). A pattern can also start with folders to look in, like `/etc/host*` or `../docs/*.md`, and a `\` in one is the same as a `/`, so Windows paths work too. `globMatches` checks one path against a pattern:

```zyn
import std.fs.{makeDirectory, writeFile, walkFiles, glob, globMatches}

makeDirectory("site/posts").unwrap()
writeFile("site/index.md", "").unwrap()
writeFile("site/posts/first.md", "").unwrap()
writeFile("site/posts/photo.png", "").unwrap()

println(walkFiles("site").unwrap())
println(glob("**/*.md", "site").unwrap())
println(glob("posts/*.\{png,jpg\}", "site").unwrap())
println(globMatches("src/**/*.zyn", "src/app/main.zyn"))
```

None of them go into folders that are links, as a link can lead back to where it is. `deleteRecursively` removes a link itself, never what it leads to.

## Paths

These work on the text of a path, without looking at the disk. Every function here uses `/` between folders, and `normalizePath` turns `\` into `/`:

```zyn
import std.fs.{joinPath, fileName, fileExtension, fileNameWithoutExtension, parentPath, normalizePath}

let path = joinPath("src", "app/", "main.zyn")
println(path)
println(fileName(path))
println(fileExtension(path))
println(fileNameWithoutExtension(path))
println(parentPath(path))
println(parentPath("main.zyn"))
println(normalizePath("a/./b/../c"))
```

`parentPath` is `null` for a path with no folder in it.

The `path` [tagged string](strings.md#tagged-strings) joins its parts and values and tidies the result with `normalizePath`:

```zyn
import std.fs.{path}

let home = "/home/ada/"
let name = "notes"
println(path"{home}/projects/../{name}.txt")
```

```
/home/ada/notes.txt
```

## Zip files

`std.zip` packs a folder into a zip file, and unpacks one:

```zyn check
import std.zip.{unzip, zipFolder}

zipFolder("site", "site.zip").unwrap()
unzip("site.zip", "copy").unwrap()
```

`readZip` looks into a zip without unpacking it, and `parseZip` does the same with `Bytes`, such as a download. `ZipBuilder` makes one out of files, folders and what the program has in memory:

```zyn
import std.zip.{ZipBuilder, readZip}

let zip = ZipBuilder().addText("hello.txt", "Hello!").addText("docs/notes.txt", "Some notes. ".repeat(100))
zip.save("bundle.zip").unwrap()

let bundle = readZip("bundle.zip").unwrap()
for entry in bundle.entries {
    println("{entry.name}: {entry.size} bytes, {entry.compressedSize} in the zip")
}
println(bundle.readText("hello.txt").unwrap())
println("missing.txt" in bundle)
```

```
hello.txt: 6 bytes, 6 in the zip
docs/notes.txt: 1200 bytes, 24 in the zip
Hello!
false
```

- `zip.addFile("logo.png")` and `zip.addFolder("assets")` add what's on disk, under its own name or another: `zip.addFolder("assets", "files")`. `zip.add("data.bin", bytes)` adds `Bytes`.
- The same files always make the same zip, down to the last byte: it doesn't keep when they were changed.
- A zip can hold names like `../../.bashrc`, to write outside the folder it's unpacked to. `unzip` gives an `Err` for one, and unpacks nothing.
- A damaged file in a zip is an `Err` when it's read, never wrong data.
- Zips with a password, and those over 4 GB or 65,535 files, aren't supported: reading one says so.

`gzip` and `gunzip` compress one piece of data, as in `.gz` files and in what web servers send:

```zyn
import std.zip.{gunzip, gzip}

let text = "the same words again and again, ".repeat(1000)
let small = gzip(text.toBytes())
println(small.size < text.length / 50)
println(gunzip(small).unwrap().decodeToString() == text)
```

A few bytes can unpack to gigabytes. For data that comes from someone else, `gunzip(bytes, maxSize = 10_000_000)` gives an `Err` instead of filling the memory.

## Running other programs

`runCommand` runs a program, waits for it to finish, and gives its exit code and what it printed. The command is a list (the program, then each argument), and no shell is involved, so spaces and quotes in arguments need no escaping. `folder` says where it runs:

```zyn check
import std.process.{runCommand}

let result = runCommand(["git", "log", "--oneline", "-3"], folder = ".").unwrap()
if result.exitCode == 0 {
    println(result.output)
} else {
    eprintln(result.errorOutput)
}
```

The `sh` [tagged string](strings.md#tagged-strings) writes the command as one line and splits it into that list. The text splits at spaces (`'single quotes'` keep spaces in), but each value is part of one argument, whatever spaces or quotes it holds, and a list gives an argument for each item. So a value can never turn into extra arguments:

```zyn
import std.process.{sh}

let message = "fix: don't crash; really"
let files = ["a.zyn", "my notes.txt"]
println(sh"git commit -m {message} -- {files}")
println(sh"grep -r 'two words' src")
```

```
[git, commit, -m, fix: don't crash; really, --, a.zyn, my notes.txt]
[grep, -r, two words, src]
```

`runCommand(sh"git log --oneline -3")` runs it.

`runCommand` is an `Err` only when the program can't be started at all (it's not installed, say). A program that runs and fails is `Ok`, with its exit code.

A `limit` stops a program that takes too long, and gives an `Err` that says so. `env` sets environment variables for the program, on top of this one's; `null` takes one away:

```zyn check
import std.process.{runCommand}
import std.time.{seconds}

let result = runCommand(["npm", "test"], env = ["CI": "true", "NODE_OPTIONS": null], limit = 60.seconds)
match result {
    Ok(r) -> println(r.output)
    Err(message) -> eprintln(message)
}
```

```
'npm' took longer than 1m, so it was stopped
```

`runAttached` runs a program on the same terminal as yours, so what it prints shows as it goes and it can read what's typed. It gives the exit code:

```zyn check
import std.process.{runAttached}

let code = runAttached(["npm", "install"]).unwrap()
println("npm finished with {code}")
```

To talk to a program while it runs, `startProcess` starts it and gives a `Process`: `write` sends it text, `readLine` reads a line of its output (`null` once it ends), `closeInput` says there's nothing more to send, and `wait` waits for it to end and gives its exit code:

```zyn check
import std.process.{startProcess}

let sort = startProcess(["sort"]).unwrap()
sort.write("pear\napple\nfig\n").unwrap()
sort.closeInput()
var line = sort.readLine()
while line != null {
    println(line)
    line = sort.readLine()
}
println("exit code {sort.wait()}")
```

A program that runs until it's told to stop, like a server, is stopped with `stop()`. `isRunning` says whether it still runs, and `waitFor` waits only so long, giving `null` if it hasn't ended by then:

```zyn check
import std.process.{startProcess}
import std.time.{seconds}

fn main() {
    let server = startProcess(["python3", "-m", "http.server", "8080"], folder = "site").unwrap()
    defer { server.stop() }
    println("Running: {server.isRunning}")
    if server.waitFor(2.seconds) != null {
        panic("The server ended already")
    }
}
```

`stop()` asks the program to end, so it can still save its work; `stop(force = true)` ends it at once, whatever it's doing. (Windows can't ask, so there both end it.) Then `wait()` gives the exit code: 143 for one that was asked, 137 for one that was forced.

The program you start isn't stopped when yours ends: stop it in a `defer`, or in [`onShutdown`](#shutting-down-cleanly).

## The program itself

`std.system` has what the program was started with:

- `args()`: the command-line arguments, without the program's name. For flags and options, see `CommandLine` in [Command line](command-line.md#reading-options).
- `env(name)`: an environment variable, or `null` if it isn't set.
- `exit(code)`: ends the program now, with that exit code. Without it, a program exits with 0, with 70 when an error stops it, or with 1 when a [`try`](errors.md#passing-errors-on-with-try) in `main` meets an `Err`. Pending [`defer` and `use`](functions.md#defer) blocks still run first.
- `executablePath()`: the path of the running program, when the system says.
- `onShutdown { ... }`: runs code when the program is asked to stop (see below).

```zyn check
import std.system.{args, env, exit}

let home = env("HOME") ?? "/tmp"
if args().isEmpty() {
    eprintln("usage: backup FOLDER")
    exit(2)
}
println("Backing up {args()[0]} to {home}")
```

`eprintln` and `eprint` are like `println` and `print`, but they write to the error output, which stays apart from the output when it's sent to a file or another program. They need no import. To read what's typed or piped in, `std.io` has `readLine()` (a line, or `null` at the end), `readInput()` (everything) and `inputReady()` (whether there's input waiting, without waiting for it):

```zyn input="Ada\nGrace"
import std.io.{readLine}

var name = readLine()
while name != null {
    println("Hello, {name}!")
    name = readLine()
}
```

### Shutting down cleanly

`onShutdown` runs code when the program is asked to stop: by Ctrl+C, or by SIGTERM, which `kill`, Docker and systemd send to stop a program. That's the place to finish writing a file, close connections or say goodbye:

```zyn check
import std.system.{onShutdown}
import std.time.{sleep, seconds}

fn main() {
    onShutdown({ println("Saving the queue...") })
    while true {
        // work until stopped
        sleep(1.seconds)
    }
}
```

The blocks run one after the other, the newest first, and then the program ends, with exit code 130 after Ctrl+C or 143 after SIGTERM (the codes shells use for those). A second Ctrl+C while they run stops it at once. They don't run when the program ends by itself or calls `exit()`: for code that runs whenever a function ends, use [`defer`](functions.md). `zyn run` passes SIGTERM on to the program it runs, and Ctrl+C reaches it directly, so it shuts down the same way. Windows has Ctrl+C but no SIGTERM.

[`serve`](http.md#running-a-server) uses it to stop a server cleanly.
