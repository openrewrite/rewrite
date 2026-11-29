// cells: Use-site variance and wildcards
// cells: Lower bounds
// cells: Upper bounds
import java.util.List;

class Probe {
    List<String> ofString = null;
    List<Object> ofObject = null;
    List<? extends Object> ofExtendsObject = null;
    List<? super String> ofSuperString = null;
    List<?> ofAnything = null;
    String anArgument = "";
    Object aTopArgument = 1;
}
