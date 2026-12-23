# Saving a file while its program is being debugged puts the new code into it: the program goes on, with the objects and
# variables it had. In the interpreter, on the JVM, and in a JVM that was running before the debugger came.
# (editor.zyn is the editor. It waits for what the program prints, so nothing depends on how fast anything is)
mkdir -p lib
cat > app.zyn <<'EOF'
import lib.words.{greeting}
import std.time.{milliseconds, sleep}

class Counter(let name: String) {
    var count = 0
    fn next(): String {
        count += 1
        return "{name}"
    }
}

let SIZE = 2

fn line(counter: Counter): String = "{greeting()} from {counter.next()}"

fn main() {
    let counter = Counter("the first counter")
    let shown = { text: String -> text }
    var last = ""
    while counter.count < 100_000 {
        let now = shown(line(counter))
        if now != last {
            println(now)
            last = now
        }
        sleep(5.milliseconds)
    }
}
EOF
cat > lib/words.zyn <<'EOF'
fn greeting(): String = "hello"
EOF
cp app.zyn app.before
cp lib/words.zyn words.before
cat > editor.zyn <<'EOF'
import std.concurrent.{Lock, spawn}
import std.fs.{readFile, writeFile}
import std.json.{Json, bool, get, int, items, jsonOf, parseJson, stringify, text}
import std.process.{Process, startProcess}
import std.system.{args, env, exit}
import std.time.{milliseconds, minutes, sleep}

let ZYN = env("ZYN") ?? panic("ZYN isn't set")

class Editor(let debugger: Process) {
    var asked = 0
    let writing = Lock()
    // What the program printed, and what the debugger said
    var printed = ""

    fn send(command: String, arguments: Json): Int {
        writing.lock()
        defer { writing.unlock() }
        asked += 1
        let message = jsonOf(["seq": asked, "type": "request", "command": command, "arguments": arguments]).stringify()
        debugger.write("Content-Length: {message.utf8Size()}\r\n\r\n{message}")
        return asked
    }

    // Asks for something all the time. A message's line only ends with the next one's header, so without this the last
    // one wouldn't be read
    fn keepAsking() {
        while true {
            sleep(50.milliseconds)
            send("threads", jsonOf([:]))
        }
    }

    // Reads until a message that [fits], and gives it
    fn waitFor(fits: (Json) -> Bool): Json {
        while true {
            let line = debugger.readLine() ?? panic("the debugger ended")
            if !line.startsWith("\{") {
                continue
            }
            let message = parseJson(line.substringBeforeLast("Content-Length")).unwrap()
            let body = message.get("body")
            if message.get("event")?.text() == "output" {
                printed += body?.get("output")?.text() ?? ""
            }
            if fits(message) {
                return message
            }
        }
    }

    fn ask(command: String, arguments: Json = jsonOf([:])): Json {
        let number = send(command, arguments)
        return waitFor({ m -> m.get("request_seq")?.int() == number })
    }

    // Waits until the program prints [line], which it does when that's another one than before
    fn waitForLine(line: String) {
        while !"\n{printed}".contains("\n{line}\n") {
            waitFor({ _ -> true })
        }
        println("prints: {line}")
    }

    // Saves [file] with [old] as [new], and has the program reloaded. When it isn't paused, any function can be running
    // just then, so what the debugger says of that is left out
    fn change(file: String, old: String, new: String, paused: Bool = false) {
        let code = readFile(file).unwrap()
        if !code.contains(old) {
            panic("{file} has no {old}")
        }
        writeFile(file, code.replace(old, new)).unwrap()
        let answer = ask("hotReload").get("body")
        let message = answer?.get("message")?.text() ?? "nothing"
        let shown = if paused { message } else { message.substringBefore("\nRunning now") }
        println("{if answer?.get("broken")?.bool() == true { "broken" } else { "" }}> {shown}")
    }

    fn breakAt(file: String, line: Int?) {
        ask("setBreakpoints", jsonOf(["source": ["path": file], "breakpoints": if line == null { [] } else { [["line": line]] }]))
    }

    // Waits for the breakpoint, and prints where it is
    fn showStop() {
        let thread = waitFor({ m -> m.get("event")?.text() == "stopped" }).get("body")?.get("threadId")?.int()
        let frames = ask("stackTrace", jsonOf(["threadId": thread])).get("body")?.get("stackFrames")?.items() ?? []
        println("stopped in {frames.take(2).map({ f -> "{f.get("name")?.text()}, line {f.get("line")?.int()}" }).joinToString("; ")}")
    }
}

fn main() {
    let mode = args()[0]
    let folder = args()[1]
    let editor = Editor(startProcess([ZYN, "dap"]).unwrap())
    spawn { editor.keepAsking() }
    // Fails, instead of waiting forever for an answer that doesn't come
    spawn {
        sleep(4.minutes)
        println("The debugger didn't answer in time")
        exit(1)
    }
    editor.ask("initialize", jsonOf(["adapterID": "zyn"]))
    if mode == "attach" {
        editor.send("attach", jsonOf(["program": "{folder}/app.zyn", "port": args()[2].toInt().unwrap()]))
    } else {
        editor.send("launch", jsonOf(["program": "{folder}/app.zyn", "jvm": mode == "jvm"]))
    }
    editor.waitFor({ m -> m.get("event")?.text() == "initialized" })
    editor.ask("configurationDone")
    if mode != "attach" {
        editor.waitForLine("hello from the first counter")
    }

    editor.change("lib/words.zyn", "hello", "good morning")
    if mode != "attach" {
        editor.waitForLine("good morning from the first counter")
    }
    // A new function and variable, and one worked out again
    editor.change("app.zyn", "let SIZE = 2\n", "let SIZE = 3\nlet MARK = \"!\"\n\nfn loud(text: String): String = text.uppercase() + MARK.repeat(SIZE)\n")
    editor.change("app.zyn", "= \"\{greeting()} from", "= \"\{loud(greeting())} from")
    if mode != "attach" {
        editor.waitForLine("GOOD MORNING!!! from the first counter")
    }
    // A lambda that main() made, and a method of an object that's there
    editor.change("app.zyn", "text: String -> text", "text: String -> \"[\{text}]\"")
    editor.change("app.zyn", "return \"\{name}\"", "return \"\{name.uppercase()}\"")
    if mode != "attach" {
        editor.waitForLine("[GOOD MORNING!!! from THE FIRST COUNTER]")
    }
    editor.change("lib/words.zyn", "\"good morning\"", "\"good evening\" + 1.nope()")
    editor.change("lib/words.zyn", " + 1.nope()", "")
    editor.change("lib/words.zyn", "fn ", "// Lines above move the code\n\nfn ")
    // A breakpoint in code that moved, and new code while the program is paused there
    editor.breakAt("{folder}/lib/words.zyn", 3)
    editor.showStop()
    editor.change("lib/words.zyn", "evening", "night", paused = true)
    editor.breakAt("{folder}/lib/words.zyn", null)
    editor.ask("continue", jsonOf(["threadId": 1]))
    if mode != "attach" {
        editor.waitForLine("[GOOD NIGHT!!! from THE FIRST COUNTER]")
    }
    // What the objects that are there can't become
    editor.change("app.zyn", "var count = 0", "var count = 0\n    var last = 0")
    editor.ask("disconnect", jsonOf(["terminateDebuggee": mode != "attach"]))
    exit(0)
}
EOF
here=$(pwd -W 2>/dev/null || pwd)
for mode in run jvm; do
    echo "== $mode"
    cp app.before app.zyn
    cp words.before lib/words.zyn
    "$ZYN" run editor.zyn $mode "$here"
done
echo "== attach"
cp app.before app.zyn
cp words.before lib/words.zyn
"$ZYN" build app.zyn -o app.jar >built.txt 2>&1 || cat built.txt
# (The program makes the file a moment after it was started)
: >printed.txt
java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0 -jar app.jar >printed.txt 2>&1 &
program=$!
while kill -0 $program && ! grep -q "hello from" printed.txt; do sleep 0.1; done
"$ZYN" run editor.zyn attach "$here" "$(sed -n 's/^Listening.*: *//p' printed.txt | sed -n 1p | tr -d '\r')"
sleep 0.5
kill $program
tr -d '\r' <printed.txt | grep -v Listening
