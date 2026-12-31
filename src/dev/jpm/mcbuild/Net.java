package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Downloads that are not Maven artifacts: Mojang's files and the version lists of the platforms.
 */
final class Net {
    private static final int ATTEMPTS = 4;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    private Net() {
    }

    /**
     * Downloads a file, and checks it when its SHA-1 is known.
     */
    static void download(String url, String sha1, Path target) throws IOException {
        requireOnline(url);
        Log.debug("downloading " + url);
        send(url, HttpResponse.BodyHandlers.ofFile(target));
        if (sha1 != null && !sha1.equalsIgnoreCase(Store.hash(target, "SHA-1"))) {
            Files.deleteIfExists(target);
            throw new IOException(url + " does not have the checksum " + sha1);
        }
    }

    /**
     * The text at a URL, always asked for again.
     */
    static String text(String url) {
        requireOnline(url);
        try {
            return new String(send(url, HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new McBuildException("Could not read " + url + ": " + e.getMessage(), e);
        }
    }

    private static void requireOnline(String url) {
        if (Store.offline()) throw new McBuildException(url + " is needed, but jpm is offline");
    }

    private static <T> HttpResponse<T> send(String url, HttpResponse.BodyHandler<T> body) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", "jpm-mc-build")
                .build();
        for (int attempt = 1; ; attempt++) {
            IOException failure;
            try {
                HttpResponse<T> response = CLIENT.send(request, body);
                int status = response.statusCode();
                if (status == 200) return response;
                failure = new IOException(url + " answered " + status);
                if (status < 500 && status != 429) throw new McBuildException(failure.getMessage(), failure);
            } catch (IOException e) {
                failure = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            if (attempt == ATTEMPTS) throw failure;
            try {
                Thread.sleep(1000L << attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
    }
}
