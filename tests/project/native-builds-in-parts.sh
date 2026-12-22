# A big program's C is compiled in parts, each kept until its C changes. ZYN_BIG_PROGRAM makes this small one big
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
export ZYN_BIG_PROGRAM=0
mkdir -p app/src/shapes && cd app
printf 'project {\n    name = "app"\n}\n' > build.zyn
cat > src/shapes/area.zyn <<'END'
import std.math.{sqrt}

interface Shape {
    fn area(): Float
}

data Side(length: Float)

enum Size { Small, Big(by: Int) }

let UNIT = Side(1.0)
var measured = 0

class Square(let side: Side) : Shape {
    override fn area(): Float {
        measured += 1
        return side.length * side.length
    }
}

fn Shape.size(): Size = if area() < 10.0 { Small } else { Big(area().toInt() - 10) }

fn diagonal(s: Square): Float = sqrt(2.0 * s.area())
END
cat > src/main.zyn <<'END'
import shapes.area
import shapes.area.{Shape, Square, Side, UNIT, diagonal, size}

class Circle(let radius: Float) : Shape {
    override fn area(): Float = 3.0 * radius * radius
}

fn main() {
    let shapes: List<Shape> = [Square(UNIT), Circle(2.0), Square(Side(4.0))]
    for s in shapes {
        println("{s.area()}: {s.size()}")
    }
    println(diagonal(Square(Side(3.0))) > 4.24)
    println(["one", "two", "three", "four", "five", "six", "seven", "eight", "nine"].map({ w -> w.length }).sorted())
    println(area.measured)
    println(runCatching({ shapes[3] }))
}
END
$ZYN build --native -o app1 && ./app1
echo "== an edit: the parts that changed are compiled again"
parts=$(ls -d home/build/*/parts-*/ ../home/build/*/parts-*/ 2>/dev/null | head -1)
objects() { (cd "$parts" && for o in *.o; do cksum "$o"; done | sort); }
ls "$parts" | grep -c '\.o$' > /dev/null && echo "there are parts"
objects > ../before
sed 's/3\.0 \* radius/4.0 * radius/' src/main.zyn > ../main.zyn && cp ../main.zyn src/main.zyn
$ZYN build --native -o app2 && ./app2
objects > ../after
echo "changed: $(comm -13 ../before ../after | wc -l | tr -d ' ')"
echo "== and with --debug"
$ZYN build --native --debug -o app3 && ./app3 | head -2
