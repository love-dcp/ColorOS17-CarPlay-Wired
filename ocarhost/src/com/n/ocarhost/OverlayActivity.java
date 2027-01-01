package com.n.ocarhost;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Transparent trampoline: un-stops the app and starts OverlayService. */
public class OverlayActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getIntent() != null && getIntent().getBooleanExtra("pingOnly", false)) {
            finish();
            return;
        }
        int displayId = getIntent() != null ? getIntent().getIntExtra("displayId", 0) : 0;
        Intent svc = new Intent(this, OverlayService.class);
        svc.putExtra("displayId", displayId);
        try {
            startService(svc);
        } catch (Throwable ignored) {
        }
        finish();
    }
}
