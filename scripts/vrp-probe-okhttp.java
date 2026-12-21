// Asks the mirror exactly as QuestShelf does - OkHttp, the app's own defaults, the app's own headers -
// and prints which protocol it negotiated. That is the one number that tells the two remaining
// explanations apart: if OkHttp offers h2 and gets it, the app should pass and the headset's refusal was
// something else; if OkHttp falls back to HTTP/1.1 here, the guard will refuse it on a Quest too.
//
// Run with the app's own jars on the classpath (okhttp, okio, kotlin-stdlib from the Gradle cache).
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class VrpProbeOkHttp {
    public static void main(String[] args) throws Exception {
        String key = args.length > 0 ? args[0] : "6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091";
        String agent = args.length > 1 ? args[1] : "rclone/v1.70";
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder()
                .url("https://go.srcdl1.xyz/meta.7z")
                .header("X-API-Key", key)
                .header("User-Agent", agent)
                .header("Range", "bytes=0-1023")
                .build();
        try (Response response = client.newCall(request).execute()) {
            long len = response.body() != null ? response.body().bytes().length : -1L;
            System.out.println("OKHTTP status=" + response.code() + " protocol=" + response.protocol()
                    + " body=" + len + " contentRange=" + response.header("Content-Range"));
            System.exit(response.isSuccessful() ? 0 : 1);
        }
    }
}
