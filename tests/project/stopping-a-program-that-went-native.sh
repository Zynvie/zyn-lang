# A program that zyn run has handed over to its native build stops with zyn, however zyn is stopped
case "$(uname -s)" in
    MINGW* | MSYS*)
        # No signals to send on Windows
        cat "$(dirname "$0")/stopping-a-program-that-went-native.windows"
        exit 0
        ;;
esac
cat >forever.zyn <<'Z'
import std.fs.{appendFile}
import std.time.{sleep, milliseconds}

fn main() {
    while true {
        appendFile("ticks.txt", "tick\n")
        sleep(10.milliseconds)
    }
}
Z
for signal in TERM KILL; do
    rm -f ticks.txt
    ZYN_SWITCH_AT=6 ZYN_SWITCH_LOG=1 "$ZYN" run forever.zyn 2>&1 &
    zyn=$!
    until [ -f ticks.txt ] && [ "$(wc -l <ticks.txt)" -gt 20 ]; do sleep 0.05; done
    kill -$signal $zyn
    wait $zyn 2>/dev/null
    echo "$signal: exit code $?"
    sleep 0.3
    ticks=$(wc -l <ticks.txt)
    sleep 0.3
    [ "$(wc -l <ticks.txt)" -eq "$ticks" ] && echo "it has stopped"
done
