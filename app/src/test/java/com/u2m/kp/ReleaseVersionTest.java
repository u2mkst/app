package com.u2m.kp;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReleaseVersionTest {
    @Test public void compareNumericPartsAndPreventDowngrade() {
        assertTrue(ReleaseVersion.isNewer("2.1.4", "2.1.3"));
        assertTrue(ReleaseVersion.isNewer("2.1.10", "2.1.9"));
        assertFalse(ReleaseVersion.isNewer("2.1.3", "2.1.4"));
        assertFalse(ReleaseVersion.isNewer("2.1", "2.1.0"));
    }
}
