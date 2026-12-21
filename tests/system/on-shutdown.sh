# onShutdown runs its blocks, newest first, when the program gets SIGTERM or Ctrl+C (SIGINT), then ends with 143 or 130.
# zyn run passes SIGTERM on to the program it built. serve answers the request it's answering before it stops
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        # No signals to send on Windows
        cat "$(dirname "$0")/on-shutdown.windows"
        exit 0
        ;;
esac
cat > app.zyn <<'ZYN'
import std.system.{onShutdown, args}
import std.fs.{writeFile}
import std.time.{sleep, seconds}

fn main() {
    onShutdown({ println("closing the database") })
    onShutdown({ println("saying goodbye") })
    writeFile("ready-{args()[0]}", "").unwrap()
    sleep(60.seconds)
    println("not reached")
}
ZYN
cat > server.zyn <<'ZYN'
import std.http.{serve, textResponse}
import std.system.{onShutdown}
import std.fs.{writeFile}
import std.time.{sleep, seconds}

fn main() {
    onShutdown({ println("server stopped") })
    let result = serve(18321, { _ ->
        writeFile("answering", "").unwrap()
        sleep(1.seconds)
        textResponse("slow answer")
    })
    println(result)
}
ZYN
cat > client.zyn <<'ZYN'
import std.http.{httpGet}
import std.system.{exit}

fn main() {
    match httpGet("http://127.0.0.1:18321/") {
        Ok(r) -> println(r.body)
        Err(e) -> {
            println(e)
            exit(1)
        }
    }
}
ZYN
waitFor() {
    i=0
    while [ ! -f "$1" ] && [ $i -lt 600 ]; do sleep 0.2; i=$((i + 1)); done
}
for mode in "" --native --jvm; do
    $ZYN run $mode app.zyn "term$mode" > out.txt 2>&1 &
    pid=$!
    waitFor "ready-term$mode"
    kill -TERM $pid
    wait $pid
    echo "SIGTERM ${mode:-interpreted}: exit $?"
    cat out.txt
done
$ZYN run app.zyn int > out.txt 2>&1 &
pid=$!
waitFor ready-int
kill -INT $pid
wait $pid
echo "SIGINT interpreted: exit $?"
cat out.txt
$ZYN build --native -o client client.zyn > /dev/null
for mode in "" --native --jvm; do
    rm -f answering
    $ZYN run $mode server.zyn > server.txt 2>&1 &
    pid=$!
    i=0
    while ! ./client > /dev/null 2>&1 && [ $i -lt 300 ]; do sleep 0.2; i=$((i + 1)); done
    rm -f answering
    ./client > client.txt &
    client=$!
    waitFor answering
    kill -TERM $pid
    wait $pid
    echo "serve ${mode:-interpreted}: exit $?"
    cat server.txt
    wait $client
    cat client.txt
done
