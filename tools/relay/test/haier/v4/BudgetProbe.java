package haier.v4;

import android.media.MediaPlayer;
import java.lang.reflect.Field;

public final class BudgetProbe {
  public static void seek(MediaPlayer player, long pos) {
    Relay.beforeSeek(player, pos, false);
  }

  public static boolean within(MediaPlayer player, int expected, int retained) throws Exception {
    Relay r = Relay.active(player);
    Field budget = Relay.class.getDeclaredField("budget");
    Field working = Relay.class.getDeclaredField("working");
    budget.setAccessible(true);
    working.setAccessible(true);
    for (int i = 0; i < 60; i++) {
      int used = working.getInt(r);
      if (budget.getInt(r) != expected || used < 0 || used > expected) return false;
      if (used == retained) return true;
      Thread.sleep(20);
    }
    return false;
  }

  public static boolean empty(MediaPlayer player) throws Exception {
    Relay r = Relay.active(player);
    Field budget = Relay.class.getDeclaredField("budget");
    Field working = Relay.class.getDeclaredField("working");
    budget.setAccessible(true);
    working.setAccessible(true);
    for (int i = 0; i < 25; i++) {
      if (budget.getInt(r) == 0 && working.getInt(r) == 0) return true;
      Thread.sleep(20);
    }
    return false;
  }
}
