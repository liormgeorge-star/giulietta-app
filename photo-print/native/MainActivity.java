package com.liorg.photoprint;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(PhotoPrintPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
