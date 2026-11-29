// cells: Annotations that change a type
import java.lang.annotation.ElementType;
import java.lang.annotation.Target;

@Target(ElementType.TYPE_USE)
@interface Marked {}

class Probe {
    String plain = "";
    @Marked String annotated = "";
    Object aTop = "";
}
