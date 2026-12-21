# A Java class's protected field is for its subclasses: elsewhere, x.name is its getter (event.player is
# PlayerEvent's getPlayer()). A public field is still read as the field
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r'; }
mkdir -p app/src/com/example && cd app
printf 'project {\n    name = "fields"\n}\n' > build.zyn
cat > src/com/example/Event.java <<'Z'
package com.example;

public class Event {
    protected String player;
    public int count = 3;

    public Event(String player) {
        this.player = player;
    }

    public String getPlayer() {
        return "player " + player;
    }

    public int getCount() {
        return -1;
    }
}
Z
cat > src/main.zyn <<'Z'
jimport com.example.Event

fn main() {
    let event = Event("Ada")
    println(event.player)
    println(event.count)
}
Z
$ZYN run 2>&1 | quiet
echo "run: $?"
