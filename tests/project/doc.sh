# zyn doc: a page for each file, with its declarations' signatures and comments, links and search
mkdir -p shapes/src/geo && cd shapes
printf 'project {\n    name = "shapes"\n    version = "1.0.0"\n}\n' > build.zyn
cat > src/geo/shapes.zyn <<'Z'
// Shapes and their areas.
//
// Measure one with [Shape.area], or two with [doubled].

// A point on a plane.
data Point(x: Int, y: Int)

/// How a shape is drawn.
enum Style {
    Filled,
    Outline
}

// Something with an area.
interface Shape {
    // The area in square units.
    fn area(): Int
}

// A rectangle.
class Rect(let w: Int, var h: Int) : Shape {
    // Width times height: `Rect(2, 3).area()` is 6.
    override fn area(): Int = w * h
}

// The area of [shape], twice:
//
// ```
// doubled(Rect(1, 2))
// ```
fn doubled(shape: Shape): Int {
    return shape.area() * 2
}

// Moves a point to the right.
fn Point.moved(dx: Int): Point = Point(x + dx, y)

let ORIGIN = Point(0, 0)

test "not documented" {
    assertEq(doubled(Rect(1, 2)), 4)
}
Z
printf 'import geo.shapes.{Rect, doubled}\n\n// Uses [doubled].\nfn main() {\n    println(doubled(Rect(2, 3)))\n}\n' > src/main.zyn
$ZYN doc
echo "doc: $?"
ls build/doc build/doc/assets
# Each declaration, as an anchor, with its signature as written (tags taken out)
grep -o 'class="api" id="[^"]*"' build/doc/geo.shapes.html
sed -n '/<article>/,/<\/article>/p' build/doc/geo.shapes.html | sed -e 's/<pre class="api-sig">/\nsig: /g' -e 's/<div class="api-doc">/\ndoc: /g' -e 's/<p>/\n/g' | sed -e 's/<[^>]*>//g' -e 's/&quot;/"/g' | grep -v '^ *$'
grep -o '<a href="[^"]*"><code>[^<]*</code></a>' build/doc/*.html
grep -o '"title":"[^"]*"' build/doc/assets/search-index.js
$ZYN doc -o site > /dev/null
echo "doc -o: $?"
ls site
echo 'fn broken( {' > src/bad.zyn
$ZYN doc
echo "doc: $?"
