package com.eandab0t.eanhost.pythonprobe;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.util.UUID;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class EmbeddedPythonTest {
    @Test public void actualAndroidInterpreterAndSQLite() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root = new File(context.getCacheDir(), "probe-" + UUID.randomUUID());
        try {
            JSONObject one = new JSONObject(EmbeddedPython.tick(context, root));
            JSONObject two = new JSONObject(EmbeddedPython.tick(context, root));
            assertEquals("CPython", one.getString("implementation"));
            assertTrue(one.getString("python").startsWith("3.11."));
            assertTrue(one.getInt("bits") == 32 || one.getInt("bits") == 64);
            assertFalse(one.getString("openssl").isEmpty());
            assertEquals(1, one.getInt("ticks"));
            assertEquals(2, two.getInt("ticks"));
            assertTrue(new File(root, "probe.sqlite3").isFile());
        } finally {
            File[] children = root.listFiles();
            if (children != null) for (File child : children) child.delete();
            root.delete();
        }
    }
}
