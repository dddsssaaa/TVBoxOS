package com.github.tvbox.haierdiag.test45;

import android.app.*;
import android.content.Intent;
import android.os.*;
import java.lang.reflect.*;

// Run against the signed diagnostic package only. No production fault switch.
public class RouteCheck extends Instrumentation {
  String src, id;
  volatile boolean sent;
  long target, baseline, previous, interrupted;
  int phase;
  String originalFlag;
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
    if (b.getString("position") != null) target = Long.parseLong(b.getString("position"));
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
      SystemClock.sleep(target > 0 ? 12000 : 6500);
      final Activity d =
          startActivitySync(screen("Detail").putExtra("sourceKey", src).putExtra("id", id));
      for (int i = 0; i < (target > 0 ? 1300 : 150) && !sent && failure == null; i++) {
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
                  if (target > 0) {
                    if (view != null) recovery(view, video);
                    return;
                  }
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
      if (sent) SystemClock.sleep(target > 0 ? 24000 : 95000);
      Bundle result = new Bundle();
      result.putString("injected", Boolean.toString(sent));
      finish(sent ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    } catch (Throwable e) {
      Bundle result = new Bundle();
      result.putString("error", e.toString());
      finish(Activity.RESULT_CANCELED, result);
    }
  }

  private void note(String event, long pos, String flag) {
    Bundle b = new Bundle();
    b.putString("event", event + " pos=" + pos + " flag=" + flag);
    sendStatus(1, b);
  }

  // Test-only: let real playback advance between each injected callback. A newly
  // prepared player or a frozen frame near the target cannot satisfy the test.
  private void recovery(Object view, Object video) throws Exception {
    Class<?> type = view.getClass();
    int state = (Integer) type.getMethod("getCurrentPlayState").invoke(view);
    if (state != 3 && state != 7) return;
    long pos = (Long) type.getMethod("getCurrentPosition").invoke(view);
    String flag = (String) read(video, "playFlag");
    if (phase == 0) {
      if (pos < 2500) return;
      note("playing", pos, flag);
      phase = 1;
      if (Math.abs(pos - target) > 10000)
        type.getMethod("seekTo", long.class).invoke(view, Math.max(1, target - 4500));
      return;
    }
    if (Math.abs(pos - (phase == 1 ? target : interrupted)) > 20000) return;
    if (phase == 3 && originalFlag.equals(flag)) return;
    if (baseline == 0 || pos < previous) baseline = pos;
    previous = pos;
    if (pos - baseline < 4500) return;
    baseline = previous = 0;
    if (phase == 1) {
      originalFlag = flag;
      interrupted = pos;
      note("inject_early_completion", pos, flag);
      phase = 2;
      type.getMethod("onCompletion").invoke(view);
    } else if (phase == 2) {
      if (!originalFlag.equals(flag)) throw new AssertionError("switched before retry");
      note("reconnected_inject_error", pos, flag);
      interrupted = pos;
      phase = 3;
      type.getMethod("onError").invoke(view);
    } else {
      note("switched_and_advancing", pos, flag);
      sent = true;
    }
  }
}
