// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Host test of the panel's arithmetic (PanelGeometry): nothing of Android's is needed. */
public final class PanelGeometryTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        // A 1488 x 2266 panel fitted in a 2400 x 1080 view spans x = 378..2022. While the
        // surface is still 1080 wide (the portrait it had), both edges must fit inside it.
        float shortAxis = PanelGeometry.surfaceScale(2400, 1080);
        float longAxis = PanelGeometry.surfaceScale(1080, 2400);
        check(Math.round(378 * shortAxis) == 170 && Math.round(2022 * shortAxis) == 910, "both edges fit the held surface");
        check(Math.round(1080 * longAxis) == 2400, "the long axis fills the held surface");
        check(Math.round(-200 * shortAxis) == -90, "a rectangle past the view keeps its side");
        // The OPD2515 turned: the view is 2560 x 1600, the surface still 1600 x 2560.
        check(Math.round(2560 * PanelGeometry.surfaceScale(2560, 1600)) == 1600
                && Math.round(1600 * PanelGeometry.surfaceScale(1600, 2560)) == 2560, "a turned tablet fills its held surface");
        // Settled, or one of the two not known yet: nothing is scaled.
        check(PanelGeometry.surfaceScale(2400, 2400) == 1f, "a settled surface is not scaled");
        check(PanelGeometry.surfaceScale(0, 1080) == 1f && PanelGeometry.surfaceScale(1080, 0) == 1f
                && PanelGeometry.surfaceScale(-1, 1080) == 1f, "an unknown size is not scaled");
        System.out.println("PanelGeometryTest passed");
    }
}
