#define SHAPES_VERSION 3
#define SHAPES_NAME "shapes"
#define SHAPES_SCALE 1.5

static inline long long area(long long w, long long h) { return w * h; }
static inline double scaled(double x) { return x * SHAPES_SCALE; }
static inline const char *shape_name(int sides) {
    return sides == 3 ? "triangle" : sides == 4 ? "square" : 0;
}
static inline int is_even(int n) { return n % 2 == 0; }
