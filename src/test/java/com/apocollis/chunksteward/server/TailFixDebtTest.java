package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TailFixDebtTest {

    @Test
    void aSettledDebtIsNeverDue() {
        TailFixDebt debt = new TailFixDebt();
        debt.owe(0, 3, 4, 100);
        assertTrue(debt.settle(0, 3, 4));
        assertFalse(debt.settle(0, 3, 4));
        assertEquals(0, debt.overdue(10_000, 1200).size());
    }

    @Test
    void anUnsettledDebtComesDueOnceAfterTheLimit() {
        TailFixDebt debt = new TailFixDebt();
        debt.owe(0, 3, 4, 100);
        debt.owe(-1, 9, 9, 500);
        assertEquals(0, debt.overdue(1299, 1200).size());
        List<int[]> due = debt.overdue(1300, 1200);
        assertEquals(1, due.size());
        assertEquals(3, due.get(0)[1]);
        assertEquals(1, debt.size());
        assertEquals(0, debt.overdue(1300, 1200).size());
    }

    @Test
    void owingAgainRestartsTheClockAndTheBookIsBounded() {
        TailFixDebt debt = new TailFixDebt();
        debt.owe(0, 1, 1, 0);
        debt.owe(0, 1, 1, 1000);
        assertEquals(0, debt.overdue(1200, 1200).size());
        for (int i = 0; i < TailFixDebt.CAP + 50; i++) {
            debt.owe(0, i, 0, 5);
        }
        assertTrue(debt.size() <= TailFixDebt.CAP);
    }
}
