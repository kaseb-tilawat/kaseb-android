package com.kaseb.tilawat;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Full offline app: all 114 surahs (Opus mono, ~18 kbps) live inside assets/audio and are
 * played straight from the local files. No network is used at all.
 */
public class MainActivity extends Activity {

    private WebView web;
    private String bundledJson = "[]";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        bundledJson = listBundledSurahs();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setBackgroundColor(0xFFF6F4EE);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "AndroidApp");

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.loadUrl("file:///android_asset/index.html");
    }

    private String listBundledSurahs() {
        List<Integer> nums = new ArrayList<>();
        try {
            String[] files = getAssets().list("audio");
            if (files != null) {
                for (String f : files) {
                    if (f.endsWith(".ogg") || f.endsWith(".mp3")) {
                        String base = f.substring(0, f.lastIndexOf('.'));
                        try { nums.add(Integer.parseInt(base)); } catch (NumberFormatException ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        Collections.sort(nums);
        return new JSONArray(nums).toString();
    }

    public class Bridge {
        @JavascriptInterface
        public String bundled() { return bundledJson; }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
