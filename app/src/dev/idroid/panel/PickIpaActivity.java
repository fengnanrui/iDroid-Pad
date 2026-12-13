// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Launcher entry for choosing an IPA from Android storage. */
public final class PickIpaActivity extends Activity {
    private static final int PICK_IPA = 1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        // File providers do not agree on a MIME type for IPA. InstallActivity checks the name.
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*");
        startActivityForResult(picker, PICK_IPA);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent file) {
        super.onActivityResult(request, result, file);
        if (request == PICK_IPA && result == RESULT_OK && file != null && file.getData() != null) {
            startActivity(new Intent(this, InstallActivity.class)
                    .setAction(Intent.ACTION_VIEW)
                    .setData(file.getData())
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        }
        finish();
    }
}
