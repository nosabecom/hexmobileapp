package dev.nosa.hex;

import android.content.Context;
import androidx.javascriptengine.*;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs cached desktop transformations in an isolated engine without filesystem or network APIs. */
final class ScriptTransforms {
  private static final String RUNNER =
      """
      function __hexRun(input, chain) {
        const config = hexMobileConfig.default;
        const context = Object.freeze({application: null, browserHost: null, browserUrl: null, windowTitle: null});
        let text = input;
        for (const id of chain) {
          if (id === 'lowercase') text = text.toLowerCase();
          else if (id === 'spongebob-case') {
            let upper = false;
            text = [...text].map(c => {
              if (!/\\p{L}/u.test(c)) return c;
              const result = upper ? c.toUpperCase() : c.toLowerCase();
              upper = !upper;
              return result;
            }).join('');
          } else if (id === 'no-trailing-punctuation') {
            const body = text.trimEnd();
            text = body.replace(/[.,!?;:…。！？、，；：]+$/u, '') + text.slice(body.length);
          } else {
            const transformation = config.transformations?.[id];
            if (!transformation || typeof transformation.transform !== 'function') throw new Error('Missing transformation');
            text = transformation.transform(text, context);
          }
          if (typeof text !== 'string' || text.length > 131072) throw new Error('Invalid transformation output');
        }
        return JSON.stringify({text});
      }
      """;

  private static JavaScriptSandbox sandbox;
  private static ListenableFuture<JavaScriptSandbox> connecting;
  private static JavaScriptIsolate warmIsolate;
  private static String warmBundle;
  private static boolean prewarming;

  private static synchronized JavaScriptSandbox engine(Context context) throws Exception {
    if (sandbox == null) {
      if (!JavaScriptSandbox.isSupported()) throw new IllegalStateException("Update Android System WebView for custom transformations");
      if (connecting == null) connecting = JavaScriptSandbox.createConnectedInstanceAsync(context.getApplicationContext());
      try { sandbox = connecting.get(5, TimeUnit.SECONDS); }
      catch (java.util.concurrent.ExecutionException e) { connecting = null; throw e; }
    }
    return sandbox;
  }

  private static synchronized void dropWarmIsolate() {
    if (warmIsolate != null) {
      try { warmIsolate.close(); } catch (Exception ignored) {}
      warmIsolate = null;
      warmBundle = null;
    }
  }

  private static synchronized JavaScriptIsolate ensureIsolate(Context context, String bundle) throws Exception {
    if (warmIsolate != null && Objects.equals(warmBundle, bundle)) return warmIsolate;
    dropWarmIsolate();
    JavaScriptSandbox engine = engine(context);
    if (!engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION)
        || !engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE))
      throw new IllegalStateException("Update Android System WebView for bounded custom transformations");
    IsolateStartupParameters parameters = new IsolateStartupParameters();
    parameters.setMaxHeapSizeBytes(64L * 1024 * 1024);
    JavaScriptIsolate isolate = engine.createIsolate(parameters);
    try {
      isolate.evaluateJavaScriptAsync(bundle + "\n" + RUNNER + "\n'ok';").get(1500, TimeUnit.MILLISECONDS);
      warmIsolate = isolate;
      warmBundle = bundle;
      return isolate;
    } catch (Exception e) {
      try { isolate.close(); } catch (Exception ignored) {}
      throw e;
    }
  }

  static void prewarmInBackground(Context context) {
    if (!Customizations.enabled(context) || !Customizations.hasSnapshot(context)) return;
    String bundle = Customizations.snapshot(context).optString("script", "");
    if (bundle.isBlank()) return;
    synchronized (ScriptTransforms.class) {
      if (prewarming || (warmIsolate != null && Objects.equals(warmBundle, bundle))) return;
      prewarming = true;
    }
    Context app = context.getApplicationContext();
    new Thread(() -> {
      try {
        ensureIsolate(app, bundle);
      } catch (Exception ignored) {
        // Prewarm must never surface errors; apply() handles reporting on actual dictation.
      } finally {
        synchronized (ScriptTransforms.class) { prewarming = false; }
      }
    }, "hex-js-prewarm").start();
  }

  static synchronized String apply(Context context, String bundle, List<String> chain, String text) throws Exception {
    JavaScriptIsolate isolate = ensureIsolate(context, bundle);
    String call = "__hexRun(" + JSONObject.quote(text) + ", " + new JSONArray(chain) + ");";
    try {
      String response = isolate.evaluateJavaScriptAsync(call).get(1500, TimeUnit.MILLISECONDS);
      return new JSONObject(response).getString("text");
    } catch (Exception e) {
      // Tear down immediately on error or timeout so runaway scripts are terminated cleanly.
      dropWarmIsolate();
      throw e;
    }
  }
}
