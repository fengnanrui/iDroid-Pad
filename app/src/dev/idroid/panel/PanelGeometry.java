// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** The panel's arithmetic that needs nothing of Android's: the host tests run it (tests/host/PanelGeometryTest.java). */
final class PanelGeometry {
    private PanelGeometry() {}

    /**
     * View pixels to the surface's own on one axis. A SurfaceView stretches its surface to the
     * view, and across a rotation the surface can still have its previous size while the view
     * has the new one: 1 once the two agree, and while either is not known.
     */
    static float surfaceScale(int view, int surface) {
        return view > 0 && surface > 0 && view != surface ? (float) surface / view : 1f;
    }
}
