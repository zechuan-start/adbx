package adbx;

import java.util.List;

/**
 * What wait and scroll --until look for in a tree: the nodes a selector matches, or the element
 * a ref names.
 */
interface Lookup {
    /** The matching nodes in screen order. */
    List<Node> find(Tree tree);
}
