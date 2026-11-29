// cells: Checked exceptions
import java.io.IOException;

class Throwing {
    void checked() throws IOException {}
    void twoChecked() throws IOException, InterruptedException {}
    void unchecked() {}
}

class Probe {
    Throwing aThrowing = new Throwing();
    Object aTop = 1;
}
