# What a program printed shows before it waits, also when that goes to a file (a server's "listening", say), and
# zyn profile shows the profile of a program that's stopped
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        # No signals to send on Windows
        cat "$(dirname "$0")/programs-that-run-until-stopped.windows"
        exit 0
        ;;
esac
cat > app.zyn <<'ZYN'
import std.time.{milliseconds, sleep}

fn work(): Int = (1..5000).sum()

fn main() {
    println("started")
    while true {
        work()
        sleep(20.milliseconds)
    }
}
ZYN
for command in run profile; do
    for mode in "" --native --jvm; do
        : > out.txt
        $ZYN $command $mode app.zyn > out.txt 2> err.txt &
        pid=$!
        i=0
        while ! grep -q started out.txt && [ $i -lt 600 ]; do sleep 0.1; i=$((i + 1)); done
        cat out.txt
        sleep 0.3
        kill -TERM $pid
        wait $pid 2> /dev/null
        echo "$command ${mode:-interpreted}: exit $?"
        grep "^Profile" err.txt | sed -E 's/[0-9.]+ (ns|µs|ms|s)/TIME/g'
        grep -o "work (app.zyn:3)" err.txt
    done
done
