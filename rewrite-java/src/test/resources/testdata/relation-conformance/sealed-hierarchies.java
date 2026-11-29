// cells: Sealed hierarchies and exhaustiveness
sealed interface Node permits Leaf, Branch {}
record Leaf(int value) implements Node {}
record Branch(Node left, Node right) implements Node {}

class Probe {
    Node aNode = new Leaf(1);
    Leaf aLeaf = new Leaf(1);
    Branch aBranch = new Branch(new Leaf(1), new Leaf(2));
}
