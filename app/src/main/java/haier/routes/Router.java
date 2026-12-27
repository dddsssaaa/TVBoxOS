package haier.routes;

import static haier.routes.Lines.*;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.*;
import android.widget.Toast;
import com.github.tvbox.osc.BuildConfig;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.ui.activity.*;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import haier.diag.Trace;
import haier.v4.HaierPlayer;
import haier.v4.Opening;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.*;
import xyz.doikki.videoplayer.player.VideoView;

public final class Router {
  private static final Handler ui = new Handler(Looper.getMainLooper());
  private static final ExecutorService workers = Executors.newFixedThreadPool(2);
  private static volatile Router live;
  private final Host owner;
  private final Activity activity;
  private final VodInfo video;
  private final List<Line> nativeLines;
  private final List<SourceBean> sites = new ArrayList<SourceBean>();
  private final Set<String> attempted = new HashSet<String>();
  private final Set<String> brokenTls = new HashSet<String>();
  private final String prefKey, title, director, actor, ep, home;
  private final int year;
  private final Net net = new Net();
  private final SharedPreferences prefs;
  private Line now;
  private int siteIndex, serial = 0;
  private boolean again, playing, done;
  private SourceViewModel vm;
  private String site, progress, subtitle;
  private final Recovery clock = new Recovery();
  private final String resumeKey;
  private boolean filtered;
  private String savedCuts;
  private Runnable tick;

  private static void log(String s) {
    Trace.route(s);
  }

  public interface Host {
    Activity routeActivity();

    VodInfo routeVideo();

    MyVideoView routePlayer();

    void setTip(String text, boolean loading, boolean error);

    void play(boolean reset);
  }

  private static Activity activity(Host o) {
    return o.routeActivity();
  }

  private static VodInfo model(Host o) {
    return o.routeVideo();
  }

  private static SharedPreferences prefs(Activity a) {
    return a.getSharedPreferences("haier_routes", 0);
  }

  private static String key(VodInfo v, String episode) {
    return v.sourceKey + "|" + v.id + "|" + episode;
  }

  private static boolean supported(SourceBean p) {
    return p != null
        && (p.getType() == 0 || p.getType() == 1)
        && (p.getPlayerUrl() == null || p.getPlayerUrl().trim().isEmpty());
  }

  private static String safe(String s) {
    if (s == null) return "-";
    s = s.replaceAll("[^a-zA-Z0-9_.-]", "_");
    return s.substring(0, Math.min(s.length(), 36));
  }

  private static String host(String u) {
    HttpUrl h = HttpUrl.parse(u);
    return h == null ? "" : h.host();
  }

  public static OkHttpClient.Builder tune(OkHttpClient.Builder b) {
    return Net.tune(b);
  }

  public static Opening takeOpening() {
    Router r = live;
    return r == null ? null : r.net.takeOpening();
  }

  public static void rank(DetailActivity a) {
    if (!BuildConfig.HAIER) return;
    try {
      stop();
      VodInfo v = a.routeDetail();
      if (v == null || !supported(ApiConfig.get().getSource(v.sourceKey))) return;
      Line cur = at(v);
      if (cur == null || cur.kind < 0) return;
      String good = prefs(a).getString(key(v, cur.episode), "");
      List<Line> ranked = options(v, cur, good);
      Line next = ranked.get(0);
      v.playFlag = next.flag;
      v.playIndex = next.index;
      log(
          "rank site="
              + safe(v.sourceKey)
              + " count="
              + ranked.size()
              + " pick="
              + safe(next.flag)
              + " memory="
              + (next.flag.equals(good) ? 1 : 0));
    } catch (RuntimeException e) {
      log("rank.skip " + e.getClass().getSimpleName());
    }
  }

  private Router(Host o, Line picked, String key) {
    owner = o;
    video = model(o);
    activity = activity(o);
    prefs = prefs(activity);
    title = video.name;
    year = video.year;
    actor = video.actor;
    director = video.director;
    home = key;
    now = picked;
    ep = picked.episode;
    prefKey = key(video, ep);
    resumeKey =
        "time|"
            + prefKey
            + (match(video.seriesMap.get(picked.flag), ep) == picked.index
                ? ""
                : "|" + picked.flag + "|" + picked.index);
    nativeLines = options(video, picked, prefs.getString(prefKey, ""));
    String best = prefs.getString(prefKey + ".site", "");
    if (title != null && title.length() <= 100 && year > 0 && !ep.isEmpty()) {
      for (SourceBean p : ApiConfig.get().getSourceBeanList()) {
        if (p.getType() != 1
            || !p.isSearchable()
            || !supported(p)
            || p.getKey() == null
            || p.getKey().equals(home)
            || p.getApi() == null
            || !p.getApi().startsWith("https://")) continue;
        if (p.getKey().equals(best)) sites.add(0, p);
        else sites.add(p);
      }
    }
  }

  public static void start(
      Host o,
      SourceViewModel vm,
      String site,
      String flag,
      String progress,
      String url,
      String sub,
      boolean reset) {
    if (!BuildConfig.HAIER) {
      vm.getPlay(site, flag, progress, url, sub);
      return;
    }
    try {
      Router r = live;
      if (r == null
          || r.owner != o
          || !r.again
          || !flag.equals(r.now.flag)
          || !url.equals(r.now.url)) {
        stop();
        if (activity(o) == null || !supported(ApiConfig.get().getSource(site))) {
          vm.getPlay(site, flag, progress, url, sub);
          return;
        }
        Line cur = at(model(o));
        if (cur == null || cur.kind < 0 || !cur.url.equals(url)) {
          vm.getPlay(site, flag, progress, url, sub);
          return;
        }
        r = new Router(o, cur, site);
        live = r;
        if (reset) r.clearCheckpoint();
        else {
          r.clock.restore(r.prefs.getLong(r.resumeKey, 0));
          r.filtered = r.prefs.getBoolean(r.resumeKey + ".filtered", false);
          r.savedCuts = r.prefs.getString(r.resumeKey + ".cuts", null);
        }
      }
      r.again = false;
      r.vm = vm;
      r.site = site;
      r.progress = progress;
      r.subtitle = sub;
      r.begin();
    } catch (RuntimeException e) {
      log("start.default " + e.getClass().getSimpleName());
      stop();
      vm.getPlay(site, flag, progress, url, sub);
    }
  }

  private boolean valid() {
    if (live != this
        || done
        || activity.isFinishing()
        || model(owner) != video
        || activity(owner) != activity) return false;
    if (activity instanceof DetailActivity) {
      DetailActivity a = (DetailActivity) activity;
      return a.ownsPreview(owner)
          && a.routeDetail() != null
          && now.flag.equals(a.routeDetail().playFlag)
          && a.routeDetail().playIndex == now.index;
    }
    return true;
  }

  private void status(String message, boolean error) {
    owner.setTip(message, !error, error);
  }

  private void begin() {
    net.discardOpening();
    attempted.add(now.url);
    final int turn = ++serial;
    playing = false;

    log(
        "try "
            + attempted.size()
            + " "
            + safe(now.flag)
            + " "
            + (now.kind == 0 ? "direct" : "page"));
    final boolean page = now.kind == 1;
    status((page ? "正在读取播放页面 · " : "正在检查播放线路 · ") + now.flag, false);
    final String url = now.url;
    workers.execute(
        new Runnable() {
          public void run() {
            final String target = page ? net.resolvePage(url) : url;
            final String result = target == null ? "unresolved" : net.check(target, workers);
            ui.post(
                new Runnable() {
                  public void run() {
                    if (!valid() || turn != serial) return;
                    if (page) {
                      // Preserve the chosen line, its progress key and the provider's exact query.
                      boolean verified = "media".equals(result);
                      log(
                          "page "
                              + safe(now.flag)
                              + " "
                              + result
                              + (verified ? " native" : " webview"));
                      dispatch(verified ? target : url);
                      return;
                    }
                    log("probe " + safe(now.flag) + " " + result);
                    if ("tls".equals(result)) brokenTls.add(host(url));
                    if ("media".equals(result)
                        || "unknown".equals(result)
                        || "http403".equals(result)
                        || "http401".equals(result)) {
                      dispatch(url);
                    } else advance(result);
                  }
                });
          }
        });
  }

  private void dispatch(String target) {
    playing = true;
    final int turn = serial;
    clock.start(SystemClock.elapsedRealtime());
    tick =
        new Runnable() {
          public void run() {
            if (!valid() || turn != serial || !playing) return;
            MyVideoView view = owner.routePlayer();
            long time = SystemClock.elapsedRealtime();
            int state = view == null ? VideoView.STATE_IDLE : view.getCurrentPlayState();
            if (state == VideoView.STATE_PAUSED || !activity.hasWindowFocus()) {
              clock.lastMove = time;
            } else {
              if (state == VideoView.STATE_PLAYING
                  || state == VideoView.STATE_BUFFERING
                  || state == VideoView.STATE_BUFFERED) {
                try {
                  if (clock.sample(time, view.getCurrentPosition(), view.getDuration())) {
                    prefs
                        .edit()
                        .putString(prefKey, now.flag)
                        .putString(prefKey + ".site", backupSite(now.flag))
                        .apply();
                    log(
                        "success "
                            + safe(now.flag)
                            + " advancing pos="
                            + clock.position
                            + " total="
                            + clock.duration);
                    checkpoint();
                  }
                } catch (IllegalStateException ignored) {
                }
                if (clock.advancing && time - clock.savedAt >= 12000) checkpoint();
              }
              if (clock.expired(time)) {
                problem(clock.advancing ? "stall" : "startup-timeout");
                return;
              }
            }
            if (turn == serial && playing) ui.postDelayed(this, 1000);
          }
        };
    ui.postDelayed(tick, 1000);
    vm.getPlay(site, now.flag, progress, target, subtitle);
  }

  private void checkpoint() {
    if (clock.position <= 0) return;
    prefs
        .edit()
        .putLong(resumeKey, clock.position)
        .putBoolean(resumeKey + ".filtered", filtered)
        .putString(resumeKey + ".cuts", savedCuts)
        .apply();
    clock.savedAt = SystemClock.elapsedRealtime();
  }

  private void clearCheckpoint() {
    prefs
        .edit()
        .remove(resumeKey)
        .remove(resumeKey + ".filtered")
        .remove(resumeKey + ".cuts")
        .apply();
  }

  public static boolean filtered(MyVideoView view) {
    Router r = live;
    return r != null && r.owner.routePlayer() == view && r.valid() && r.filtered;
  }

  public static String cuts(MyVideoView view) {
    Router r = live;
    return r != null && r.owner.routePlayer() == view && r.valid() ? r.savedCuts : null;
  }

  public static void timeline(MyVideoView view, boolean filtered, long mapped, String cuts) {
    Router r = live;
    if (r == null || r.owner.routePlayer() != view || !r.valid()) return;
    if (r.clock.target > 0 && mapped > 0 && r.clock.target != mapped) r.clock.translate(mapped);
    r.savedCuts = cuts;
    r.filtered = filtered;
  }

  public static long resume(Host o, String key, long cached) {
    Router r = live;
    if (r == null || r.owner != o || !r.valid() || !r.progress.equals(key)) return cached;
    if (r.clock.target <= 0) r.clock.restore(cached);
    if (r.clock.target > 0) log("resume " + safe(r.now.flag) + " at=" + r.clock.target);
    return r.clock.target;
  }

  public static void finishEpisode(Host o) {
    Router r = live;
    if (r == null || r.owner != o || !r.valid()) return;
    r.playing = false;
    r.clearCheckpoint();
    stop();
  }

  public static boolean completed(MyVideoView view) {
    Router r = live;
    if (r == null || r.owner.routePlayer() != view || !r.valid()) return false;
    if (!r.playing) return true;
    if (r.clock.duration <= 0) {
      try {
        r.clock.duration = view.getDuration();
      } catch (IllegalStateException ignored) {
      }
    }
    if (r.clock.earlyEnd()) {
      r.problem("early-end");
      return true;
    }
    finishEpisode(r.owner);
    return false;
  }

  public static boolean seek(MyVideoView view, long pos, long from, boolean restart) {
    Router r = live;
    if (r == null || r.owner.routePlayer() != view || !r.valid() || !r.playing) return false;
    r.clock.seek(pos, from, SystemClock.elapsedRealtime());
    r.checkpoint();
    log("seek target=" + pos + " from=" + from + " restart=" + restart);
    if (!restart) return false;
    r.restart("seek", true);
    return true;
  }

  public static boolean failure(Host o) {
    Router r = live;
    if (r == null || r.owner != o || !r.valid()) return false;
    if (r.playing) r.problem("player");
    return true;
  }

  private void problem(String reason) {
    boolean retry = clock.interrupt();
    checkpoint();
    restart(reason, retry);
  }

  private void restart(final String reason, final boolean retry) {
    playing = false;
    final int turn = ++serial;
    if (tick != null) ui.removeCallbacks(tick);
    MyVideoView view = owner.routePlayer();
    Object player = view == null ? null : view.getMediaPlayer();
    log(
        reason
            + " "
            + safe(now.flag)
            + " pos="
            + clock.position
            + " total="
            + clock.duration
            + " target="
            + clock.target
            + " retry="
            + retry
            + (player instanceof HaierPlayer ? " " + ((HaierPlayer) player).stats() : ""));
    // Never release MediaPlayer inside its own completion callback.
    ui.post(
        new Runnable() {
          public void run() {
            if (!valid() || serial != turn) return;
            if (retry) {
              if (!"seek".equals(reason))
                Toast.makeText(activity, "播放中断，正在原线路续播", Toast.LENGTH_SHORT).show();
              again = true;
              owner.play(false);
            } else advance(reason);
          }
        });
  }

  private final Map<String, String> backupSources = new HashMap<String, String>();

  private String backupSite(String flag) {
    String s = backupSources.get(flag);
    return s == null ? home : s;
  }

  private void advance(String reason) {
    if (!valid()) return;
    ++serial;
    playing = false;
    if (tick != null) ui.removeCallbacks(tick);
    if (!"lookup".equals(reason)) log("failed " + safe(now.flag) + " " + reason);
    for (Line l : nativeLines) {
      if (l.kind == 0 && !attempted.contains(l.url)) {
        switchTo(l);
        return;
      }
    }
    if (siteIndex < Math.min(3, sites.size())) {
      final SourceBean p = sites.get(siteIndex++);
      final int turn = serial;
      status("正在查找同一集的备用线路 · " + p.getName(), false);
      log("lookup " + safe(p.getKey()));
      workers.execute(
          new Runnable() {
            public void run() {
              List<Line> fresh = Collections.emptyList();
              try {
                fresh = net.find(p, title, year, director, actor, ep);
              } catch (Exception e) {
                log("lookup.error " + safe(p.getKey()) + " " + Net.reason(e));
              }
              final List<Line> found = fresh;
              ui.post(
                  new Runnable() {
                    public void run() {
                      if (!valid() || turn != serial) return;
                      log("matched " + safe(p.getKey()) + " count=" + found.size());
                      for (Line x : found) {
                        if (attempted.contains(x.url) || brokenTls.contains(host(x.url))) continue;
                        String flag = p.getName() + "·" + x.flag;
                        if (video.seriesMap.containsKey(flag)) continue;
                        List<VodInfo.VodSeries> one = new ArrayList<VodInfo.VodSeries>();
                        one.add(
                            new VodInfo.VodSeries(
                                video.seriesMap.get(now.flag).get(now.index).name, x.url));
                        add(video, flag, one);
                        if (activity instanceof DetailActivity)
                          add(((DetailActivity) activity).routeDetail(), flag, one);
                        backupSources.put(flag, p.getKey());
                        nativeLines.add(new Line(flag, x.url, ep, 0));
                      }
                      advance("lookup");
                    }
                  });
            }
          });
      return;
    }
    for (Line l : nativeLines) {
      if (l.kind == 1 && !attempted.contains(l.url) && !brokenTls.contains(host(l.url))) {
        switchTo(l);
        return;
      }
    }
    done = true;
    net.stop();
    log("exhausted count=" + attempted.size());
    status("没有可播放的同集线路，请手动选择其他来源", true);
  }

  private static void add(VodInfo v, String flag, List<VodInfo.VodSeries> one) {
    if (!v.seriesMap.containsKey(flag)) v.seriesMap.put(flag, one);
    for (VodInfo.VodSeriesFlag f : v.seriesFlags) if (flag.equals(f.name)) return;
    v.seriesFlags.add(new VodInfo.VodSeriesFlag(flag));
  }

  private static void set(VodInfo v, Line l) {
    v.playFlag = l.flag;
    v.playIndex = l.index;
    for (VodInfo.VodSeriesFlag f : v.seriesFlags) f.selected = l.flag.equals(f.name);
  }

  private void switchTo(Line l) {
    log("switch " + safe(now.flag) + " to " + safe(l.flag));
    now = l;
    again = true;
    set(video, l);
    Toast.makeText(activity, "自动切换至 " + l.flag, Toast.LENGTH_SHORT).show();
    if (activity instanceof DetailActivity) {
      DetailActivity a = (DetailActivity) activity;
      set(a.routeDetail(), l);
      a.playSelectedRoute();
    } else owner.play(false);
  }

  public static void leave(Host o) {
    Router r = live;
    if (r != null && r.owner == o) stop();
  }

  private static void stop() {
    Router r = live;
    if (r != null && r.playing && r.clock.advancing) r.checkpoint();
    live = null;
    if (r != null) {
      r.done = true;
      r.net.stop();
      if (r.tick != null) ui.removeCallbacks(r.tick);
    }
  }
}
