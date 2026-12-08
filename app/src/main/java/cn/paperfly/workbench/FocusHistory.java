package cn.paperfly.workbench;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Pure-Java record of the order in which cards were actually focused. Used to return to the
 * previously used app when the current one is dismissed. Kept free of Android/window types so it
 * can be unit tested on the JVM.
 */
final class FocusHistory {
    private final ArrayDeque<Integer> order = new ArrayDeque<>();
    private int capacity;

    FocusHistory(int capacity) { this.capacity = Math.max(1, capacity); }

    /** Records that {@code id} was just focused. Most-recent stays last. */
    void record(int id) {
        if (id < 0) return;
        order.remove(Integer.valueOf(id));
        order.addLast(id);
        while (order.size() > capacity) order.removeFirst();
    }

    /** Removes a dismissed card from the history. */
    void forget(int id) { order.remove(Integer.valueOf(id)); }

    /**
     * Returns the most recently focused id still present in {@code available}, or -1 when there is
     * no previous app (meaning the host should go to an empty shell).
     */
    int previous(Iterable<Integer> available) {
        Iterator<Integer> it = order.descendingIterator();
        while (it.hasNext()) {
            int id = it.next();
            for (int candidate : available) if (candidate == id) return id;
        }
        return -1;
    }

    void clear() { order.clear(); }

    int size() { return order.size(); }
}
