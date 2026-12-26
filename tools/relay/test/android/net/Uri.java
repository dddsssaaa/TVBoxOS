package android.net;

public final class Uri {
  final String uri;

  private Uri(String s) {
    uri = s;
  }

  public static Uri parse(String s) {
    return new Uri(s);
  }

  public String toString() {
    return uri;
  }
}
