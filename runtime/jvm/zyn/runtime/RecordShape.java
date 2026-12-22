package zyn.runtime;

/**
 * The layout of a data type, or of one enum variant: its type's name (Shape), its own name (Circle)
 * and its fields. Records with the same shape object are the same kind of value.
 */
public final class RecordShape {
    public final String typeName;
    public final String name;
    public final String[] fields;
    public final boolean isVariant;
    /** A toString() from the type's body, or null to print as Name(field=value, ...). */
    public java.util.function.Function<Record, String> show;
    /** The type's own compareTo(other), used for sorting, or null. */
    public java.util.function.ToLongBiFunction<Record, Object> compare;

    public RecordShape(String typeName, String name, String[] fields, boolean isVariant) {
        this.typeName = typeName;
        this.name = name;
        this.fields = fields;
        this.isVariant = isVariant;
    }
}
