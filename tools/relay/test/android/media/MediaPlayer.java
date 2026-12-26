package android.media;

public class MediaPlayer {
  public String url;

  public void stop() {
    url = null;
  }

  public void setDataSource(
      android.content.Context c, android.net.Uri source, java.util.Map headers) {
    url = source.toString();
  }
}
