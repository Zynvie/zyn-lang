package demo;

public abstract class Shape {
    public abstract double area();

    public abstract int corners();

    public String describe() {
        return getClass().getSimpleName() + " with area " + area() + " and " + corners() + " corners";
    }
}
