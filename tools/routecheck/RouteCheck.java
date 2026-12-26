package com.github.tvbox.haierdiag.test45;

import android.app.*;
import android.content.Intent;
import android.os.*;
import java.lang.reflect.*;

// Run against the signed diagnostic package only. No production fault switch.
public class RouteCheck extends Instrumentation {
  String src, id;
  volatile boolean sent;
  volatile Throwable failure;

  private static Object read(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    src = b.getString("source");
    id = b.getString("id");
    start();
  }

  private Intent screen(String name) {
    return new Intent()
        .setClassName(getTargetContext(), "com.github.tvbox.osc.ui.activity." + name + "Activity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
  }

  public void onStart() {
    try {
      startActivitySync(screen("Home"));
      SystemClock.sleep(6500);
      final Activity d =
          startActivitySync(screen("Detail").putExtra("sourceKey", src).putExtra("id", id));
      for (int i = 0; i < 150 && !sent && failure == null; i++) {
        SystemClock.sleep(200);
        runOnMainSync(
            new Runnable() {
              public void run() {
                try {
                  if (d.isFinishing()) return;
                  Object video = read(d, "vodInfo"), fragment = read(d, "playFragment");
                  if (video == null
                      || fragment == null
                      || !src.equals(read(video, "sourceKey"))
                      || !id.equals(read(video, "id"))) return;
                  Object view = read(fragment, "mVideoView");
                  if (view == null
                      || (Integer) view.getClass().getMethod("getCurrentPlayState").invoke(view)
                          != 1) return;
                  Method error =
                      fragment
                          .getClass()
                          .getDeclaredMethod("errorWithRetry", String.class, boolean.class);
                  error.setAccessible(true);
                  error.invoke(fragment, "test: startup failed", false);
                  sent = true;
                  Bundle note = new Bundle();
                  note.putString("event", "simulated_startup_failure");
                  sendStatus(1, note);
                } catch (Throwable e) {
                  failure = e;
                }
              }
            });
      }
      if (failure != null) throw failure;
      if (sent) SystemClock.sleep(95000);
      Bundle result = new Bundle();
      result.putString("injected", Boolean.toString(sent));
      finish(sent ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    } catch (Throwable e) {
      Bundle result = new Bundle();
      result.putString("error", e.getClass().getSimpleName());
      finish(Activity.RESULT_CANCELED, result);
    }
  }
}
