// cells: Generic method inference
import java.util.List;

class Probe {
    List<String> ofString = java.util.Collections.emptyList();
    List<Integer> ofInteger = java.util.Collections.emptyList();
    List<Object> ofObject = java.util.Collections.emptyList();

    void infer() {
        var inferred = java.util.List.of("");
        var inferredNumber = java.util.List.of(1);
    }
}
