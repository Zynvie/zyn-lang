package demo.jetbrains;

import java.lang.annotation.*;

/** Like JetBrains' @Nullable: kept only in the class file, so reflection can't see it. */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.TYPE_USE})
public @interface Nullable {
}
