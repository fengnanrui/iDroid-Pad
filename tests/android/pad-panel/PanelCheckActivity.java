// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.os.Bundle;

/** Hosts the production view without starting a guest or opening another app's files. */
public final class PanelCheckActivity extends Activity {
    PanelView panel;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        panel = new PanelView(this, () -> {});
        setContentView(panel);
    }
}
