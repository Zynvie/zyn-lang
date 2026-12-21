# On SIGTERM, a scheduled job's run that's going on finishes, no more runs start, and then the other onShutdown
# blocks run
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        # No signals to send on Windows
        cat "$(dirname "$0")/scheduled-jobs-finish-on-shutdown.windows"
        exit 0
        ;;
esac
cat > app.zyn <<'ZYN'
import std.concurrent.{every}
import std.system.{onShutdown, args}
import std.fs.{writeFile}
import std.time.{sleep, milliseconds, seconds}

fn main() {
    onShutdown({ println("goodbye") })
    var runs = 0
    every(100.milliseconds, startNow = true) {
        runs += 1
        println("run {runs} started")
        writeFile("running-{args()[0]}", "").unwrap()
        sleep(1.seconds)
        println("run {runs} finished")
    }
}
ZYN
waitFor() {
    i=0
    while [ ! -f "$1" ] && [ $i -lt 600 ]; do sleep 0.2; i=$((i + 1)); done
}
for mode in "" --native --jvm; do
    $ZYN run $mode app.zyn "job$mode" > out.txt 2>&1 &
    pid=$!
    waitFor "running-job$mode"
    kill -TERM $pid
    wait $pid
    echo "${mode:-interpreted}: exit $?"
    cat out.txt
done
