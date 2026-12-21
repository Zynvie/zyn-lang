package zyn.runtime;

import java.util.Arrays;

/** A value of a data type (User("Ada", 36)) or an enum variant (Circle(2.0), Red). Never changes. */
public final class Record {
    public final RecordShape shape;
    public final Object[] values;

    public Record(RecordShape shape, Object[] values) {
        this.shape = shape;
        this.values = values;
    }

    /** user.copy(age = 37): a new record with some values replaced. [changed] has null for "keep". */
    public Record copyWith(Object[] changed, boolean[] given) {
        Object[] v = values.clone();
        for (int i = 0; i < v.length; i++) if (given[i]) v[i] = changed[i];
        return new Record(shape, v);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Record r && r.shape == shape && Arrays.equals(r.values, values);
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(shape) * 31 + Arrays.hashCode(values);
    }

    /** User(name=Ada, age=36), Red, or Ok(42) for Results. Matches the interpreter. */
    @Override
    public String toString() {
        if (shape.show != null) return shape.show.apply(this);
        if (values.length == 0 && shape.isVariant) return shape.name;
        if (shape.typeName.equals("Pair") && values.length == 2) return "(" + Zyn.str(values[0]) + ", " + Zyn.str(values[1]) + ")";
        if (shape.typeName.equals("Result") && values.length == 1) return shape.name + "(" + Zyn.str(values[0]) + ")";
        StringBuilder sb = new StringBuilder(shape.name).append("(");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(shape.fields[i]).append("=").append(Zyn.str(values[i]));
        }
        return sb.append(")").toString();
    }
}
