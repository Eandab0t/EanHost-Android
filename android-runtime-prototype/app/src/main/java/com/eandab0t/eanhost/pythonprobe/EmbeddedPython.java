package com.eandab0t.eanhost.pythonprobe;

import android.content.Context;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import java.io.File;

/** Only the bundled, bounded probe is exposed. No arbitrary code execution. */
public final class EmbeddedPython {
    private EmbeddedPython() {}

    public static synchronized String tick(Context context, File dataDir) {
        if (!Python.isStarted()) {
            Python.start(new AndroidPlatform(context.getApplicationContext()));
        }
        return Python.getInstance().getModule("host_probe")
            .callAttr("tick", dataDir.getAbsolutePath()).toJava(String.class);
    }
}
