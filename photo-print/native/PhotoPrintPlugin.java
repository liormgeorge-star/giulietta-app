package com.liorg.photoprint;

import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Android's WebView ignores window.print(), so the page sends the finished
 * print layout here as HTML. It is loaded into an off-screen WebView and handed
 * to the system PrintManager, which opens the normal Android print dialog
 * (Default Print Service / Mopria / the printer maker's plugin).
 */
@CapacitorPlugin(name = "PhotoPrint")
public class PhotoPrintPlugin extends Plugin {
    // Held so the WebView is not garbage-collected while the print job is being laid out.
    private WebView printView;

    @PluginMethod
    public void print(PluginCall call) {
        final String html = call.getString("html");
        final String job = call.getString("jobName", "Photos");
        final String paper = call.getString("paper", "a4");
        if (html == null || html.isEmpty()) {
            call.reject("No pages to print");
            return;
        }
        getActivity().runOnUiThread(() -> {
            WebView wv = new WebView(getContext());
            wv.getSettings().setJavaScriptEnabled(false);
            wv.setWebViewClient(new WebViewClient() {
                private boolean started = false;

                @Override
                public void onPageFinished(WebView view, String url) {
                    if (started) return;
                    started = true;
                    // Give large images a moment to finish decoding before layout.
                    view.postDelayed(() -> {
                        try {
                            PrintManager pm = (PrintManager) getActivity().getSystemService(Context.PRINT_SERVICE);
                            PrintDocumentAdapter adapter = view.createPrintDocumentAdapter(job);
                            PrintAttributes.MediaSize size = "4x6".equals(paper)
                                    ? PrintAttributes.MediaSize.NA_INDEX_4X6
                                    : PrintAttributes.MediaSize.ISO_A4;
                            PrintAttributes attrs = new PrintAttributes.Builder()
                                    .setMediaSize(size.asPortrait())
                                    .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                                    .build();
                            pm.print(job, adapter, attrs);
                            JSObject ret = new JSObject();
                            ret.put("started", true);
                            call.resolve(ret);
                        } catch (Exception e) {
                            call.reject("Could not open the print dialog: " + e.getMessage());
                        }
                    }, 400);
                }
            });
            printView = wv;
            wv.loadDataWithBaseURL("https://localhost/", html, "text/html", "UTF-8", null);
        });
    }

    /** Opens Android's printing settings, where print services (Default Print Service, Mopria, the printer maker's plugin) are turned on and printers are added. */
    @PluginMethod
    public void openPrintSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_PRINT_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not open print settings: " + e.getMessage());
        }
    }
}
