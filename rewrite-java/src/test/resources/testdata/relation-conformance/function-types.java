// cells: Function-type assignability
import java.util.function.Function;
import java.util.function.Supplier;

class Probe {
    Function<String, Integer> stringToInt = s -> 1;
    Function<Object, Integer> objectToInt = o -> 1;
    Supplier<String> givesString = () -> "";
    Runnable takesNothing = () -> {};
    String anArgument = "";
    Integer aResult = 1;
}
