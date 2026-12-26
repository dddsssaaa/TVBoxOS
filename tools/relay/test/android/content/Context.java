package android.content;

public class Context {
  public static final String ACTIVITY_SERVICE = "activity";
  public final android.app.ActivityManager memory = new android.app.ActivityManager();

  public Object getSystemService(String name) {
    return memory;
  }

  public java.io.File getCacheDir() {
    return new java.io.File("test-cache");
  }
}
