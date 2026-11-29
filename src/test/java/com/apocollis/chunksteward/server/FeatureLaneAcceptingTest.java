package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FeatureLaneAcceptingTest {

    @Test
    void respectsEnabledAndConfiguredMaxQueued() {
        assertFalse(FeatureWindow.accepting(false, 0, 24));
        assertTrue(FeatureWindow.accepting(true, 0, 8));
        assertFalse(FeatureWindow.accepting(true, 8, 8));
        assertFalse(FeatureWindow.accepting(true, 9, 8));
        assertTrue(FeatureWindow.accepting(true, 23, 24));
        assertFalse(FeatureWindow.accepting(true, 24, 24));
    }
}
