// Asks the mirror for its list archive once, from the Java virtual machine - i.e. from roughly the
// client stack QuestShelf itself uses (OkHttp sits on the JVM's TLS) - rather than from curl or rclone.
//
// The mirror refuses this PC right now while Rookie Sideloader fetches from it in the same minutes, and
// the differences left are the client, not the address or the key. This probe exists so the three
// clients can be compared in the same minute: rclone (Go TLS, what Rookie drives), curl, and the JVM.
// Prints one line: JVM <status> <bytes-of-header> and exits 0 on 200/206, 1 otherwise.
//
// Run:  "<Android Studio jbr>/bin/java" scripts/vrp-probe-jvm.java [key]
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class VrpProbeJvm {
    public static void main(String[] args) throws Exception {
        String key = args.length > 0 ? args[0] : "6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091";
        HttpRequest request =
                HttpRequest.newBuilder(URI.create("https://go.srcdl1.xyz/meta.7z"))
                        .timeout(Duration.ofSeconds(45))
                        .header("X-API-Key", key)
                        .header("User-Agent", "rclone/v1.72.1")
                        .header("Range", "bytes=0-1023")
                        .GET()
                        .build();
        HttpClient http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(30))
                        .build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        System.out.println(
                "JVM " + response.statusCode() + " body=" + response.body().length + " total="
                        + response.headers().firstValue("Content-Range").orElse(response.headers()
                                .firstValue("Content-Length")
                                .orElse("?")));
        System.exit(response.statusCode() == 200 || response.statusCode() == 206 ? 0 : 1);
    }
}
