package demo;

import java.lang.annotation.*;

/** Marks methods that Bus calls, like an event system would. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Listen {
    String value() default "";
    int level() default 1;
    Priority priority() default Priority.NORMAL;
    String[] tags() default {};
}
