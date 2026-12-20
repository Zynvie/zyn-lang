#define TOOLS_LIMIT 10

static inline double half(double x) { return x / 2; }
static inline void each(int count, void (*callback)(int)) { for (int i = 0; i < count; i++) callback(i); }
struct point { int x; int y; };
static inline int sum(struct point p) { return p.x + p.y; }
