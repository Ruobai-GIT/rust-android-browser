package dev.m0browser.test;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** This activity runs in the separate test package with only framework classes on its classpath. */
public final class LinkReceiverActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        String data = intent.getDataString();
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.hasCategory(Intent.CATEGORY_BROWSABLE)
                && ("compassdemo://article/42".equals(data) || "https://links.example.test/read/42".equals(data))
                && !intent.hasExtra("injected") && !intent.hasExtra("browser_fallback_url")
                && intent.getClipData() == null && (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
            sendBroadcast(new Intent("dev.m0browser.test.APP_LINK_RECEIVED").setPackage("dev.m0browser")
                    .putExtra("received", data));
        }
        finish();
    }
}
