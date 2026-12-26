package haier.diag;

import android.content.Context;
import com.github.tvbox.osc.BuildConfig;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import org.json.JSONObject;

/** No endpoint or credentials in the repository or CI artifact. */
final class Session {
    static final String VERSION = BuildConfig.VERSION_NAME;
    static String URL, TOKEN;
    static long BEGIN, END;

    static void load(Context context) {
        if (!BuildConfig.DEBUG) return;
        try {
            BufferedReader input = new BufferedReader(new InputStreamReader(
                    context.getAssets().open("haier-session.json"), "UTF-8"));
            String data;
            try { data = input.readLine(); } finally { input.close(); }
            JSONObject cfg = new JSONObject(data);
            long from = cfg.getLong("begin") * 1000L;
            long until = cfg.getLong("end") * 1000L;
            if (until <= from || until - from > 4L * 3600000L) return;
            URL = "http://" + cfg.getString("host") + ":" + cfg.getInt("port") + "/tv";
            TOKEN = cfg.getString("token");
            BEGIN = from;
            END = until;
        } catch (Exception ignored) {
            // A missing session is the normal local-only configuration.
        }
    }
}
