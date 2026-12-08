package cn.paperfly.workbench;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class FocusHistoryTest {
    @Test public void recordsMostRecentLastAndReturnsPrevious() {
        FocusHistory history = new FocusHistory(8);
        history.record(1);
        history.record(2);
        history.record(3);
        assertEquals(3, history.previous(Arrays.asList(1, 2, 3)));
        history.forget(3);
        assertEquals(2, history.previous(Arrays.asList(1, 2, 3)));
    }

    @Test public void reRecordingMovesIdToMostRecentWithoutDuplicates() {
        FocusHistory history = new FocusHistory(8);
        history.record(1);
        history.record(2);
        history.record(1);
        assertEquals(2, history.size());
        assertEquals(1, history.previous(Arrays.asList(1, 2)));
        history.forget(1);
        assertEquals(2, history.previous(Arrays.asList(1, 2)));
    }

    @Test public void skipsUnavailableIdsAndReturnsMinusOneWhenNoPrevious() {
        FocusHistory history = new FocusHistory(8);
        history.record(1);
        history.record(2);
        history.record(3);
        // Most recent still available is 3 (2 was used but is no longer available).
        assertEquals(3, history.previous(Arrays.asList(1, 3)));
        assertEquals(3, history.previous(Collections.singletonList(3)));
        assertEquals(-1, history.previous(Collections.<Integer>emptyList()));
    }

    @Test public void capacityEvictsOldest() {
        FocusHistory history = new FocusHistory(2);
        history.record(1);
        history.record(2);
        history.record(3);
        assertEquals(2, history.size());
        assertEquals(-1, history.previous(Collections.singletonList(1)));
        assertEquals(3, history.previous(Arrays.asList(2, 3)));
    }

    @Test public void forgetAndClear() {
        FocusHistory history = new FocusHistory(8);
        history.record(1);
        history.record(2);
        history.forget(1);
        history.forget(2);
        assertEquals(-1, history.previous(Arrays.asList(1, 2)));
        history.record(5);
        history.clear();
        assertEquals(0, history.size());
        assertEquals(-1, history.previous(Collections.singletonList(5)));
    }
}
